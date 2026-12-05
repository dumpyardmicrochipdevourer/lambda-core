# lambda-core

File swap by code without accounts. The feedback inbox still uses Pathos
administrator tokens.

Spring Boot 4, Java 21, PostgreSQL, Flyway. Metadata is kept in PostgreSQL.
Files are written to S3 when enabled. Existing files on the local volume
remain readable with their original codes until expiration.

## API

### Swap (no sign-in required)

| method | path | what |
|---|---|---|
| POST | `/api/share` | `{ttlSeconds}` — 900, 3600 or 86400 → `{code, expiresAt}` |
| PUT | `/api/share/{code}/files/{name}` | raw body → 201 `{id, name, size}` |
| GET | `/api/share/{code}` | `{code, expiresAt, files: [{id, name, size}]}` |
| GET | `/api/share/{code}/files/{id}` | download, `Range` supported |
| GET | `/api/share/{code}/archive` | all files as an uncompressed zip |

A text note is an ordinary file named `message.txt`; the page decides whether to
show it as text. Expired shares disappear within a minute. Unknown or expired
code → 404, taken name → 409, file over `LAMBDA_MAX_FILE_BYTES` → 413.
The same byte limit also applies to the whole exchange. The server reserves room
before reading the body (up to the file limit if its length is unknown).
Two uploads can run per browser session and eight overall. Code creation and
upload attempts are also rate-limited per address and overall; reads are unaffected.
A busy swap returns 429; a full exchange or swap returns 507.

### Feedback

| method | path | who | what |
|---|---|---|---|
| POST | `/api/feedback` | anyone | `{message, contact?}`, up to 8192 chars, 5 per hour per IP |
| GET | `/api/feedback` | admin | latest 200 |
| POST | `/api/feedback/{id}/read` | admin | mark as read |

`GET /actuator/health` and `/actuator/prometheus` are open; put them on their own
port with `LAMBDA_MANAGEMENT_PORT` so the gateway never serves them. Own metrics:
`lambda_share_used_bytes`, `lambda_share_reserved_bytes`, `lambda_share_limit_bytes`, `lambda_disk_free_bytes`,
`lambda_disk_floor_bytes`, `lambda_shares`,
`lambda_feedback_unread`, `lambda_uploaded_bytes_total{kind}`.

A full swap or a disk below the floor answers 507.

## Configuration

| variable | default | |
|---|---|---|
| `LAMBDA_DB_URL` | `jdbc:postgresql://localhost:5432/lambda` | |
| `LAMBDA_DB_USER` / `LAMBDA_DB_PASSWORD` | `lambda` | |
| `LAMBDA_PORT` | `8080` | |
| `LAMBDA_STORAGE_ROOT` | `./data` (`/data` in the image) | |
| `LAMBDA_MAX_FILE_BYTES` | 2 GiB | per file and per exchange |
| `LAMBDA_SHARE_TOTAL_BYTES` | 30 GB | stored and reserved bytes across all exchanges |
| `LAMBDA_S3_ENABLED` | `false` | write new swaps to S3 |
| `LAMBDA_S3_ENDPOINT` / `LAMBDA_S3_REGION` / `LAMBDA_S3_BUCKET` | — | private S3 endpoint, signing region and bucket |
| `LAMBDA_MIN_FREE_BYTES` | 1 GiB | uploads stop when the disk has less than this left |
| `LAMBDA_MANAGEMENT_PORT` | same as `LAMBDA_PORT` | where `/actuator/health` and `/actuator/prometheus` are served |
| `LAMBDA_AUTH_JWKS_URI` | `http://localhost:8081/.well-known/jwks.json` | |
| `LAMBDA_AUTH_ISSUER` | `http://localhost:8081` | must equal lambda-auth's issuer |

Supply S3 credentials through the AWS credential provider chain. Use a private
bucket without versioning, and only one core instance for the `lambda/share/`
prefix. Allow listing, reading, writing, deleting and aborting multipart uploads
for this prefix. On startup core discards interrupted multipart uploads and
counts the remaining objects against the swap limit.

## Run

```sh
./mvnw test                       # needs Docker for Testcontainers
docker build -t lambda-core .
```

The whole stack is deployed by `lambda-deploy`.
