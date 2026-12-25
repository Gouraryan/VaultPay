# VaultPay — Real-Time Digital Banking & Fraud Detection System

VaultPay is a local banking system built with Java 17, Spring Boot, Spring Cloud Gateway, Kafka, PostgreSQL and Redis. It models account balances, transfers, fraud challenges and Razorpay payments across six independently built services.

A transfer returns **HTTP 201 with a transaction ID** after the sender is debited and the transfer is recorded. Fraud screening and receiver credit happen asynchronously. Use the transaction ID to check progress and the balance endpoint to confirm settlement.

## Quick start

Install Docker with Compose v2 or later and BuildKit. Run from the repository root. Each service builds its own JAR with Maven and runs as a non-root user on Eclipse Temurin 17 JRE Alpine. No host JDK, Maven or prebuilt JAR is required.

```sh
docker compose up --build
```

Leave Compose running. In a second terminal, check startup and wait for the services to report `UP` before creating accounts.

```sh
docker compose ps
for port in 8080 8081 8082 8083 8084 8085; do
  echo "Port $port"
  curl -fsS --max-time 10 "http://127.0.0.1:$port/actuator/health"
  echo
done
```

Compose waits for the required infrastructure health checks and starts the gateway after its three HTTP backends are healthy. A running container may still be starting. For startup errors, use `docker compose logs --tail=100 <service-name>`. Stop with `docker compose down`. The PostgreSQL named volume survives this command.

> **Local development only.** Ports bind to loopback. The APIs lack authentication, notifications log OTPs, and the local Compose defaults accept unsigned payment webhooks. Use synthetic data and keep the stack private. See [Razorpay configuration](#razorpay-configuration) before connecting a provider.

## Service map

| Service | Port | Responsibility | Dependencies |
| --- | ---: | --- | --- |
| `api-gateway` | 8080 | Route HTTP requests and throttle each remote IP | Redis, Account, Transaction, Payment |
| `account-service` | 8081 | Create accounts, debit, credit, block and query balances | `account_db`, Kafka |
| `transaction-service` | 8082 | Initiate transfers, verify OTPs and compensate failed transfers | `transaction_db`, Kafka, Redis, Account via OpenFeign |
| `payment-service` | 8083 | Create INR orders and process Razorpay callbacks | `payment_db`, Kafka, Razorpay |
| `fraud-detection-service` | 8084 | Evaluate velocity, amount and balance rules | Kafka, Redis, Account via OpenFeign |
| `notification-service` | 8085 | Log transfer, OTP, fraud, refund and payment alerts | Kafka |

Use the gateway at `http://127.0.0.1:8080/api/v1` for business requests. Direct service ports are exposed for local diagnostics and bypass gateway limits.

## Architecture

Solid arrows show HTTP or OpenFeign calls. Dotted arrows carry Kafka events. The transaction service coordinates the initial debit and compensation. Kafka choreography connects the fraud decision, receiver credit and alerts.

```mermaid
flowchart TD
    C[Client] --> G[API Gateway]
    G -->|accounts| A[Account]
    G -->|transactions| T[Transaction]
    G -->|payments| P[Payment]
    R[Razorpay] -->|webhook via gateway| G
    P -->|create order| R
    T -->|1. debit sender| A
    T -. transaction.initiated .-> F[Fraud Detection]
    F -->|read remaining balance| A
    F -. fraud.check.clean .-> T
    F -. verification.required .-> T
    T -. transaction.otp.generated .-> N[Notification]
    T -. transaction.completed .-> A
    T -. transaction.completed .-> N
    T -->|Compensation: credit sender| A
    T -. transaction.refunded .-> N
    T -. fraud.detected .-> A
    T -. fraud.detected .-> N
    P -. payment.completed .-> N
    P -. payment.failed .-> N
```

### Transfer SAGA and rollback

| Trigger | Action | Result |
| --- | --- | --- |
| Transfer accepted | Debit sender via Feign, save transfer and publish `transaction.initiated` | `PROCESSING` |
| Clean decision | Publish `transaction.completed`. Account credits the receiver and Notification logs both alerts | `COMPLETED` |
| Suspicious activity | Store a six-digit OTP for five minutes and publish `transaction.otp.generated` | `PENDING_VERIFICATION` |
| Correct OTP | Delete OTP and follow the completion path | `COMPLETED` |
| Wrong OTP | Publish `fraud.detected` to block the sender, credit the sender via Feign and publish `transaction.refunded` | `FLAGGED` |
| Missing or expired OTP at verification | Credit the sender via Feign and publish `transaction.refunded` without requesting a block | `FLAGGED` |

Verification locks the transaction row and requires `PENDING_VERIFICATION`. Other states return HTTP 409. **Expiry alone does not refund funds.** A verification call must observe the missing key. The refund event reports a credit already issued by Feign.

The SAGA covers these OTP outcomes. Database writes, remote debits and Kafka sends do not share an atomic commit. A completed transaction can precede receiver credit, and the system has no general recovery mechanism for interrupted publication or failed credit.

### Redis and fraud decisions

- **Idempotency.** An optional `X-Idempotency-Key` reserves `idempotency:transfer:{key}` before debit. Identical retries replay the original response for 24 hours. A conflicting payload or pending reservation returns HTTP 409. After an ambiguous failure the reservation can remain until expiry. Check the transaction history before retrying with a new key.
- **OTP.** `verification:otp{transactionId}` stores the SecureRandom-generated challenge. The notification consumer group is `notification-service-group`.
- **Fraud checks.** The first matching rule requests verification. Braces below represent the account number, with no extra separator.

| Rule | Trigger | State |
| --- | --- | --- |
| Velocity | Sixth attempt in a fixed 60-second window | `fraud:velocity{accountNumber}` |
| Amount spike | Amount greater than 3× the previous baseline | `fraud:avg_amount{accountNumber}` starts at the first amount, then averages the previous baseline and current amount |
| Balance drain | Amount greater than 90% of a positive **post-debit** balance | Current balance fetched over OpenFeign |

The gateway uses the remote IP as its Redis rate-limit key. Accounts and transactions each configure 10 requests per second with a burst of 20. Payments configure 5 per second with a burst of 10, including webhooks. Requests from one IP can draw from the same bucket across routes. Inspect the `X-RateLimit-Remaining` and `X-RateLimit-Replenish-Rate` response headers when testing.

## Try a transfer with an OTP

Run these examples in the same Bash session with `curl` and `jq`. Use fresh accounts for a predictable first transaction. Keep account numbers as strings so leading zeros survive.

### 1. Create two accounts

```bash
BASE=http://127.0.0.1:8080/api/v1
RUN=$(date +%s)
SENDER=$(curl -fsS "$BASE/accounts" -H 'Content-Type: application/json' -d "{
  \"accountHolderName\": \"Asha Rao\", \"email\": \"asha-$RUN@example.com\",
  \"phone\": \"9000000001\", \"accountType\": \"SAVINGS\", \"initialDeposit\": 1000
}" | jq -er '.accountNumber')
RECEIVER=$(curl -fsS "$BASE/accounts" -H 'Content-Type: application/json' -d "{
  \"accountHolderName\": \"Dev Shah\", \"email\": \"dev-$RUN@example.com\",
  \"phone\": \"9000000002\", \"accountType\": \"SAVINGS\", \"initialDeposit\": 100
}" | jq -er '.accountNumber')
echo "Sender $SENDER, receiver $RECEIVER"
```

### 2. Initiate a transfer

Sending 600 leaves 400 in the sender's account. The balance threshold is 360, so this transfer should require verification.

```bash
TX=$(curl -fsS "$BASE/transactions/transfer" \
  -H 'Content-Type: application/json' \
  -H "X-Idempotency-Key: demo-$RUN" \
  -d "{
    \"senderAccountNumber\": \"$SENDER\",
    \"receiverAccountNumber\": \"$RECEIVER\",
    \"amount\": 600,
    \"description\": \"OTP demonstration\"
  }" | jq -er '.id')
echo "$TX"
curl -fsS "$BASE/transactions/$TX" | jq
```

If the result is still `PROCESSING`, repeat the GET until it shows `PENDING_VERIFICATION`. Replaying the POST returns the original snapshot. To try the clean path, use fresh accounts, a fresh key and an amount of 100.

### 3. Verify the OTP and confirm balances

Find the six-digit code for the sender in the local notification logs. Enter it before the five-minute expiry.

```bash
docker compose logs --tail=100 notification-service
read -r -p "OTP for $SENDER: " OTP
curl -fsS -X POST "$BASE/transactions/$TX/verify?otp=$OTP" | jq
curl -fsS "$BASE/accounts/$SENDER/balance"
echo
curl -fsS "$BASE/accounts/$RECEIVER/balance"
echo
```

Expect `COMPLETED`, a sender balance of 400 and an eventual receiver balance of 700. If the receiver still shows 100, repeat the balance GET after Kafka delivery. A wrong OTP triggers a refund and an account block.

## Configuration

All ten containers join `vaultpay-network`. PostgreSQL listens at `postgres:5432`, Redis at `redis:6379`, Kafka at `kafka:29092` and ZooKeeper at `zookeeper:2181`. Host Kafka clients can use `localhost:9092` or `localhost:29092`.

The three database clients use `jdbc:postgresql://postgres:5432/<db_name>`. Compose defaults `POSTGRES_USER` and `POSTGRES_PASSWORD` to `vaultpay` and passes them to each client. [Database initialization](init-databases.sql) runs only on a fresh PostgreSQL volume. If an existing volume lacks a database, inspect it before changing data.

```sh
docker compose exec postgres psql -U vaultpay -d postgres -c '\l'
```

### Razorpay configuration

The transfer demo needs no Razorpay credentials. For test orders, set these values in a local, Git-ignored `.env` file and recreate Payment with `docker compose up -d --force-recreate payment-service`.

```dotenv
RAZORPAY_KEY_ID=<test-key-id>
RAZORPAY_KEY_SECRET=<test-key-secret>
RAZORPAY_WEBHOOK_SECRET=<separate-webhook-secret>
```

`POST /api/v1/payments/create-order` creates an INR order. With a nonblank webhook secret, `POST /api/v1/payments/webhook` verifies `X-Razorpay-Signature` using HMAC-SHA256 over the raw request bytes before JSON parsing. Missing or invalid signatures return HTTP 401. A blank secret bypasses verification. The local loopback address cannot receive callbacks directly from Razorpay.

A captured payment publishes `payment.completed`. A failed payment publishes `payment.failed`. Both trigger log alerts. Neither credits a bank account.

## Tests and CI

With a local JDK 17 and Maven, run the same command as the [GitHub Actions matrix](.github/workflows/ci.yml) in each service directory.

```bash
for service in account-service transaction-service payment-service \
  fraud-detection-service notification-service api-gateway; do
  (cd "$service" && mvn -B clean test) || break
done
```

The tests use in-memory or mocked dependencies and require no live infrastructure. Docker builds skip tests. CI runs all six jobs independently on pushes and pull requests to `main`.
