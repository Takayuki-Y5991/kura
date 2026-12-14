# Kura

Kura is a subscription billing ledger written in Clojure on Datomic. Every fact and
every rule is immutable and dated twice: when it took effect, and when it was recorded.
Nothing is deleted: a correction adds a new value, and the old one stays readable. You
can ask what a customer should have been charged for any period, as the ledger knew it
on any date, and get the reasons with the answer.

It is a pure core (`kura.core.owed`, `kura.core`), a port (`kura.port`), a Datomic
adapter (`kura.adapter.datomic`), an HTTP service, a renewal that runs on the service's own
clock, an operator's page in the browser, a command that creates a tenant, their tests and
a demo, built to show what Clojure and Datomic do well. It is not for real billing. It was
built in three stages, each with an exit agreed beforehand and met (`PRODUCT.md`): the
ledger as a library, the service with tenants and access tokens, and the billing cycle
running by itself with a page to read it.

Each tenant has a ledger of its own, a database. The service (`kura.adapter.http`) has
seven routes: a tenant's backend signs a customer up (`POST /customers`), records later
facts about a customer (`POST /customers/:customer-id/facts`), records the tenant's
terms (`POST /rules`), reads what a customer owes for a month
(`GET /customers/:customer-id/owed`) and issues it
(`POST /customers/:customer-id/issued`); an auditor reads every write made about a
customer (`GET /customers/:customer-id/history`) and every write of the terms
(`GET /rules/history`). Each request carries an OAuth 2.0 access token
that names the tenant and what the caller may do (`kura.adapter.jwt`).

For a tenant that turns renewal on, the service issues each customer's next month when it
begins, collects it through a payment port (a simulated gateway: no money moves), retries a
declined payment on the days the tenant's rule lists, and cancels the customer after the
last decline. The renewal is a workflow written as data, which resumes exactly after a
stop at any step. A tenant's operator reads a customer's account at `/operator`, on billing
arithmetic the server and the browser share (`.cljc`). Kura runs on Datomic Local, in
memory, for the tests, the demo and development, and on Datomic Pro, on dev storage or
PostgreSQL.

## The central idea

If you do not know Datomic: its database is an accumulating set of facts, each
setting one attribute of one entity (a column of a row) and stamped with the
transaction that added it. `as-of` returns a snapshot: the whole database as it was at
a past moment, as an ordinary value.

Kura keeps facts (what customers did) and rules (prices, tax rates, rounding, policies)
in the same database. So one database value, taken as of a date, holds everything known
on that date, and an old invoice is reproduced by running the same pure function on it.

No Datalog query filters facts or rules by recorded time. The past is reached only by
taking a database value as of a date or a transaction.

Each invoice line, and the invoice, carries under `:because` the facts and rules that
produced it.

```mermaid
flowchart LR
  W["record! and issue!<br/>(each transaction stamped<br/>with its recorded date)"] --> D[("Datomic: facts and rules,<br/>each with an effective date")]
  D -->|"as-known: the database value<br/>as of date Y"| R["kura.adapter.datomic readers<br/>(plain maps)"]
  R --> O["kura.core.owed<br/>invoice, adjustment<br/>(pure functions)"]
  O --> A["the invoice as known on Y,<br/>each line with :because"]
```

## The demo

The demo records one customer's *story* (a list of dated recordings, June to October
2026) and prints what was recorded on which date and what the ledger then answers. To
*issue* is to record an amount as charged or credited. An *adjustment* is the invoice
as known now, minus all already issued for the period. *Credit* is an overpayment kept
for later invoices. An excerpt:

```
3. A backdated plan change
   2026-07-20  recorded: c1 moved to pro from 2026-07-11
   The same question about July, asked after that recording, of the ledger
   as it was on two dates:
               as known 2026-07-19     as known 2026-07-20
     basic     31 days     3,100       10 days     1,000
     pro                               21 days     4,200
     subtotal              3,100                   5,200
     tax                     310                     520
     total                 3,410                   5,720
   2026-07-21  adjustment issued: 5,720 - 3,410 already issued:
     2,310 yen charged. The 3,410 issued first is not rewritten.
```

Every printed figure is read from the ledger at run time;
`the-demo-story-keeps-its-figures` checks the figures `story` returns against
hand-computed ones.

## Try it

Requires a JDK and the Clojure CLI; developed with JDK 21 and CLI 1.12. Datomic Local
runs in-process, in memory. Trying the service with a token, below, also needs Docker,
curl and jq; the tests of the code shared with the browser need Node (developed with 24).

```sh
clojure -M:test    # all tests, about 50 seconds; it ends with:
                   # Ran 223 tests containing 3070 assertions.
                   # 0 failures, 0 errors.
clojure -M:demo    # one customer's story, about 80 lines
clojure -M:cljs:shared && node target/shared-tests.js   # the shared code's tests and the page's, on Node:
                   # Ran 21 tests containing 75 assertions.
```

The same tests on Datomic Pro, the storage a deployment uses, need Docker:

```sh
docker compose -f docker/compose.yaml up -d --build   # the transactor; the first build downloads Datomic
clojure -M:test:pro    # the same tests, each tenant in a new database, deleted as the JVM exits
docker/durability.sh   # restart and backup/restore check; deletes every database on the transactor
docker compose -f docker/compose.yaml stop
```

Deleting a database does not give its storage back: each Pro test run grows the dev
storage file by about 0.25 GB (about 430 databases), and it never shrinks. See its size
with `docker system df -v | grep kura_kura-datomic-data`. When it has grown, wait until
every Kura JVM using the transactor has exited, then empty the volume:

```sh
docker compose -f docker/compose.yaml down
docker volume rm kura_kura-datomic-data
docker compose -f docker/compose.yaml up -d
```

This deletes every database on the dev transactor, the kept store (`kura-kept-…`) of the
walkthrough and anything `docker/durability.sh` left included. The dev transactor holds
nothing to keep. The backup volume (`kura_kura-datomic-backup`) and the PostgreSQL storage
of `docker/sql.yaml` are untouched. A test JVM deletes its databases after the summary
line (4–17 s measured); stopping the transactor before it has exited leaves its
`kura-<uuid>-…` databases behind, removed the same way.

`config/pro.edn` holds the dev-only password of the transactor. A real deployment reads
its secrets from the environment; see "Running Kura" below.

Every request to the service needs an access token, so even one answer needs a token
issuer: in development, Ory Hydra in Docker. On Linux with Docker Engine, this signs a
customer up with `acme`, a dev tenant, and reads what it owes for its first month:

```sh
export KURA_HOOK_KEY=$(head -c 32 /dev/urandom | base64)   # the hook's key, for both below
docker compose -f docker/hydra.yaml up -d   # the dev token issuer, on localhost:4444
clojure -M:serve   # Serving on port 8080 - Ctrl-C to stop; in another shell:

secret=$(docker exec kura-hydra hydra create client --endpoint http://127.0.0.1:4445 \
  --id acme-backend --grant-type client_credentials --audience kura \
  --scope ledger:write --scope ledger:backdate --scope ledger:issue --scope ledger:rules \
  --scope ledger:audit --metadata '{"tenant":"acme"}' --format json | jq -r .client_secret)
token() { curl -s -u "acme-backend:$secret" -d grant_type=client_credentials -d audience=kura \
  ${1:+-d "scope=$1"} http://localhost:4444/oauth2/token | jq -r .access_token; }
writer=$(token ledger:write); backdater=$(token "ledger:write ledger:backdate"); reader=$(token)
today=$(date -u +%F); next=$(date -u -d "$today +1 month" +%F)   # the service's today is UTC's
key="signup-$(date +%s)"
id=$(curl -s -H "Authorization: Bearer $writer" -H "Idempotency-Key: $key" -d "{\"plan\":\"basic\",\"from\":\"$today\"}" \
  http://localhost:8080/customers | jq -r '."customer-id"'); echo "$id"   # the new customer
owed="customers/$id/owed?start=$today&end=$next&known-on=$today"
curl -s -H "Authorization: Bearer $reader" "http://localhost:8080/$owed"
# {"subtotal":3100,"tax":310,"total":3410,"action":"charge",...}
```

The operator's page reads a customer's account in a browser: where it stands, a row a
month of what was issued and collected, one month's invoice with its reasons, and its
history; the customer and the month are in the URL, so a link can be shared. It signs in
through the same Hydra, as acme's operator, whose client may only read:

```sh
clojure -M:cljs:operator   # builds the page, before clojure -M:serve; about 10 seconds
docker exec kura-hydra hydra create client --endpoint http://127.0.0.1:4445 --id acme-operator \
  --grant-type authorization_code --response-type code --audience kura \
  --scope ledger:read --scope ledger:audit --redirect-uri http://localhost:8080/operator \
  --token-endpoint-auth-method none --metadata '{"tenant":"acme"}'
# open http://localhost:8080/operator#/cus_01JF3Q8Z7M2N4P6R8T0V2W4X6Y and sign in as
# tenant acme: the dev customer's account
```

Stop Hydra with `docker compose -f docker/hydra.yaml stop`. The whole walk, from these
steps through issuing, terms, what is refused and a new tenant on a store that lasts, and
what to change on Docker Desktop, is in [docs/walkthrough.md](docs/walkthrough.md).

## The service's rules

What a caller of the service needs, one topic to an item. The routes, their JSON form
and every status are in [ARCHITECTURE.md](ARCHITECTURE.md) under "HTTP"; the scopes, the
choice of means, the options not taken and what a real deployment must supply, under
"Authentication".

- **Tenant and token.** A request must carry an OAuth 2.0 access token, a JWT whose
  `tenant` claim names one tenant and whose `scope` claim says what it may do; Kura
  checks it and answers for that tenant only. No path names a tenant. A token whose
  tenant this service does not have is 403.
- **A token refused.** A token that is malformed, expired, signed by another key, from
  another issuer or for another audience is 401, and so is one without a `tenant` claim
  that is one non-empty string. A token without a `sub` of 1 to 255 printable ASCII
  characters is 401.
- **Terms.** A tenant's terms are rules posted to `/rules`, each with the day it takes
  effect: a price per plan (0 to 1,000,000,000 whole yen a month), a tax rate (0 to 100
  percent), an overpayment policy per plan, a rounding rule, a renewal rule and a retry
  rule.
  - A rule with the same plan and day, or the same day for a tax rate, rounding, renewal or
    retry rule,
    corrects the one on record; one corrected for a day already billed shows as an
    adjustment to issue.
  - A plan name is 1 to 32 lowercase letters, digits and hyphens, starting with a
    letter, wherever it appears.
  - A customer is signed up on a plan, or changed or moved onto one, only from a day its
    price is in force (409 otherwise, naming the plan and the day).
  - A period whose first day has no price in force for a plan it bills, such as one
    starting before the customer's first day, or a ledger with no tax rate, is 409 on
    `owed` and issuing, the message naming what to record.
  - Rules are not read back; `owed` shows under `because` the ones it used.
- **Who recorded.** Every write keeps who made it: the token's `sub` claim, which for a
  client credentials token is the client's id (`acme-backend` in the walkthrough). `owed`
  shows it as `recorded-by` beside `recorded` on each fact and rule under `because`, and
  on each issued entry; a correction shows who corrected, and what was issued keeps who
  issued it. The dev data, recorded by code at start, shows no `recorded-by`.
- **A customer's history.** `GET /customers/:customer-id/history` needs the scope
  `ledger:audit`, and that scope grants nothing else: it shows other callers' ids and
  values as they stood before a correction. It answers every write made about the
  customer, oldest first, one entry per fact in the words of the write (`sign-up`,
  `plan-change`, `plan-change-moved`, `cancellation`, `cancellation-withdrawn`,
  `discount`), `issued`, or a collection attempt and its answer (`collection`, `collected`),
  with `recorded`, `recorded-by` when made by a caller, and
  `before`, the fact as it stood, on a correction, a move or a withdrawal:

  ```
  {"history":[{"fact":"sign-up","plan":"basic","from":"2026-10-01","recorded":"2026-10-01","recorded-by":"acme-backend"},
              ...,
              {"fact":"cancellation-withdrawn","from":"2026-10-20","before":{"from":"2026-10-20","reason":"customer-request"},"recorded":"2026-10-13","recorded-by":"acme-backend"}]}
  ```

  A correction that changes nothing has no entry. Facts recorded in one list (by code,
  never over HTTP) are not marked as such, and come by kind, then by day. Rules are not in
  it; they have a history of their own. A customer never on record is 404.
- **The rules' history.** `GET /rules/history` needs `ledger:audit` too, and answers every
  write of a price, tax rate, policy, rounding, renewal or retry rule in the tenant, oldest first, in the
  words of `POST /rules`, with `recorded`, `recorded-by` and, on a correction, `before`:

  ```
  {"history":[...,
              {"fact":"price","plan":"basic","yen":3300,"tax-treatment":"exclusive","from":"2026-01-01","before":{"plan":"basic","yen":3100,"tax-treatment":"exclusive","from":"2026-01-01"},"recorded":"2026-10-02","recorded-by":"acme-backend"}]}
  ```

  A tenant with no rule on record answers an empty list. Rules recorded in one list come by
  kind, then by day, then by plan. The default rounding, used while no rounding rule is on
  record, is not a write and has no entry.
- **The request log.** The service prints one line of JSON per request on standard
  output, beside "Serving on port 8080", never with the token, the body or the
  `Idempotency-Key`:

  ```
  {"at":"2026-12-13T08:01:02.345Z","method":"POST","route":"/customers","path":"/customers","tenant":"acme","caller":"acme-backend","status":201,"ms":12}
  ```
- **The billing cycle.** A month from the day the backend chooses, normally the sign-up
  day: 12 March to 12 April, then 12 April to 12 May. `owed` and issuing take exactly
  one month, and anything else is 400. A customer's anchor day is the day of its first
  day of service; from a day on it, or a shorter month's last day, a month ends on the
  next such day, as Stripe bills: a customer signed up on 31 January runs to 28
  February, then to 31 March, then to 30 April, and 28 February to 28 March is 400 with
  the right end in the message. From any other day a month ends on the same day of the
  next month. The first issue records the anchor day, so moving the sign-up after it
  leaves the anchor where it was. A month that overlaps one already issued to the
  customer is 409; the same month again issues what is left to settle, after a
  correction, or is 409 when nothing is. Kura does not guard gaps: which day billing
  starts is the backend's.
- **Renewal.** A tenant may have Kura issue each customer's month itself: the rule
  `{"fact": "renewal", "on": true, "from": "<day>"}` on `/rules` turns it on for months whose
  first day is on or after that day, and one with `"on": false` turns it off from its day.
  The service then issues, at start and every hour, each customer's next month once it has
  begun: after the last month issued, by the anchor day, or from the first day of service.
  It is the same issue as by hand, recorded on the service's today and by `renewal`, which
  the customer's history shows as `recorded-by`. Months that began while the service was
  down are issued in order when it is up again, each on that day. A month with nothing to
  settle, as after a cancellation, is not issued, and no error is logged. Issuing by hand
  goes on beside it: a month renewal issued is settled, so issuing it by hand again is 409
  unless a correction left something to settle. A tenant with no renewal rule is as before.
- **Collection.** For a tenant whose renewal is on, Kura collects every amount issued as a
  charge on a day renewal is on, by hand or by renewal: what is due (the charge less credit
  applied) is asked of the payment port, once. The port is a simulated gateway that moves
  no money and pays everything; there is no real one. The attempt is on record, with a
  random key, before the port is asked, and its answer after; the customer's history shows
  both, recorded by `renewal`:

  ```
  {"fact":"collection","start":"2026-12-01","amount":3410,"key":"kura_...","recorded":"2026-12-14","recorded-by":"renewal"}
  {"fact":"collected","start":"2026-12-01","key":"kura_...","outcome":"paid","reference":"sim_1","recorded":"2026-12-14","recorded-by":"renewal"}
  ```

  An attempt the port did not answer is asked again on the next run under the same key,
  which a gateway answers as the first time without charging again. Nothing is collected for a refund, carried
  credit, a month with nothing due, or what was issued before renewal was on. The service
  prints a line for a tenant it issued, collected or failed for, such as
  `renewal 2026-12-14 tenant=hazel issued=1 collected=1 unanswered=0`.
- **Retries, and the last decline.** `{"fact": "retries", "days": [1, 3, 7], "from":
  "<day>"}` on `/rules` has a declined payment tried again, under a new key, one, three
  and seven days after its first decline (0 to 10 days, each 1 to 60, rising; 400
  otherwise). A paid retry ends them. When the last one the rule allows is declined, the
  customer is cancelled from the end of its last issued period, recorded by `renewal`
  with the reason `payment-failed`, as any cancellation: no month after it is issued, and
  the declined amount stays due on record. `"days": []` cancels at the first decline. The
  rule a payment follows is the one in force on the day of its first decline. With no retry
  rule, a declined payment stays declined and nothing is cancelled. A cancellation for a
  failed payment that is withdrawn is not made again.
- **The service's day is UTC.** Every write is recorded on today in UTC, by the server's
  clock, never a date from the request. Until 09:00 Tokyo time the service's today is a
  Tokyo caller's yesterday, and "before today", which needs `ledger:backdate`, is judged
  in UTC. A move needs it when either its `from` or its `to` is before today. A sign-up
  sent again under its `Idempotency-Key` needs only `ledger:write`, even once its first
  day is before today.
- **A body.** A JSON object of at most 16,384 bytes, whatever its content type (`curl -d`
  sends it as a form; that is fine).
- **A customer id.** One that is not `cus_` and a ULID is 400; a customer not on record
  is 404.
- **A cancellation is final, unless withdrawn.** It ends the customer's id: a
  plan change, or either day of a move, dated on or after it is 409, and so is a
  cancellation dated on or before one of the customer's plan changes. A cancellation
  recorded by mistake, or one the customer takes back before any unbilled time has passed,
  is withdrawn with
  `{"fact": "cancellation-withdrawn", "from": "<its day>"}` on the same route: from then on
  it counts for nothing and the id goes on, while the ledger as known before still has it.
  A customer who returns after a gap is signed up again with `POST /customers`, under a new
  id; the old id keeps its history, and linking the two is the caller's job. A withdrawal
  would bill the gap: cancelled 20 October and back 5 December, November would be owed.
  A wrong day is put right by withdrawing it, then cancelling on the right day, as two
  writes. Who withdrew it, and when, shows in the customer's history.
- **The operator's page.** `GET /operator` (with `/operator.js` and `/operator.css`) is
  served, with no token, only when the server's configuration has `:operator` (the dev
  configurations do). The page signs in with the issuer as client `<tenant>-operator`, an
  authorization code with PKCE, and sends the API only GETs, with that token: it needs
  `ledger:read` and `ledger:audit`, and a client registered with those alone cannot write.
- **What the service trusts.** The issuer, its key set URL and the audience `kura` are in
  each file under `config/` but `pro-sql.edn` (the store alone) under
  `:kura.adapter.jwt/verifier`, and the claim's name `tenant` under
  `:kura.adapter.jwt/tenant-claim` (`production.sample.edn` has placeholders for yours);
  the dev Hydra names the claim once more in `docker/hydra.yaml`, where it is also told
  to write the granted scopes as one `scope` string (`STRATEGIES_JWT_SCOPE_CLAIM`; its
  default is a list under `scp`, which Kura does not read).

## Running Kura

What an operator needs to put Kura into service, from this file and a configuration file.
Kura is still not for real billing (above); this is how it is meant to sit.

**The three commands.** Each reads the configuration file the system property
`kura.config` names, `config/<name>.edn`:

```sh
clojure -J-Dkura.config=production -M:pro:service        # the service, src/ alone on the path
clojure -J-Dkura.config=production -M:pro:tenant <name>  # create a tenant, src/ alone
clojure -M:serve                                         # development: the service with the dev data and dev token hook
```

`:service` and `:tenant` have no `demo/` on their path, so a configuration that names the
dev data stops `:service` with one line, `No such namespace: kura.demo`. `:tenant` starts
only the store, so it runs under any file; it refuses a store that does not last. The
operator's page is not served in production: `production.sample.edn` has no `:operator`,
and the page's only sign-in is the dev Hydra's login app, which asks no password.

**The configuration.** Copy `config/production.sample.edn` to `config/production.edn`
(ignored by git) and fill in your issuer: its `iss`, the audience of its tokens for Kura,
its key set's URL and the claim that names the tenant. It holds no secret: the storage's
address comes from the environment variable `KURA_DATOMIC_URI`. Started without it, the
service prints one line, `The environment variable KURA_DATOMIC_URI is not set; ...`, and
exits 1.

**TLS ends at a proxy in front.** Kura speaks plain HTTP on the configured `:port`, on every
interface, and has no TLS of its own. Put a reverse proxy that terminates TLS in front of
it, and let only the proxy reach that port. Tokens travel in the `Authorization` header,
so plain HTTP must never leave the machine or its private network.

**One Kura process per store.** A check and the write that follows it (two issues of one
period, two moves onto one day) are kept apart by a lock inside the process; a second
process on the same store would slip between them. The `tenant` command is a second
process, but it creates a database under a name of its own and renames it into place, which
holds across processes, and the running service sees the new tenant on its next request.
Run the command with the same version of Kura as the service: starting the store gives
every tenant's database the schema attributes it lacks, so a newer command would change an
older service's databases under it.

**Storage.** Datomic Pro through the peer API, a database per tenant, named by the
configured `:prefix` and the tenant's name (`kura-acme` for the prefix `kura-`). The
production storage named for Kura is PostgreSQL, and Kura has run on it (2026-12-13,
Linux, Docker Engine): Datomic Pro 1.0.7745, PostgreSQL 18.7 (the official
image `postgres:18.7-trixie`), and the PostgreSQL JDBC driver 42.7.11 on the `:pro`
classpath, the version the transactor ships. `docker/sql.yaml` starts PostgreSQL and a
second transactor that stores in it, beside the dev transactor and without changing it:

```sh
docker compose -f docker/sql.yaml up -d --build   # kura-postgres on 127.0.0.1:5433, kura-transactor-sql on 127.0.0.1:4337
clojure -J-Dkura.config=pro-sql -M:test:pro        # the whole suite on it (a fresh prefix, deleted at exit)
clojure -J-Dkura.config=pro-sql-kept -M:pro:tenant <name>   # a store that lasts; -M:pro:serve serves it
docker/durability.sh sql                           # restart, backup and restore on it; empties its storage
docker compose -f docker/sql.yaml stop
```

On it the whole suite of that day passed (164 tests, 104 s; on dev storage then, 192 tests
took 70–85 s),
a kept store gave the same answers after PostgreSQL, the transactor and the service were
each restarted, and a tenant's database restored into emptied storage gave the same
answers.
`docker/postgres-datomic.sql` is Datomic's own set-up (`bin/sql/postgres-*.sql` of the
distribution) in one file, which the image runs on an empty volume. The transactor exits
when PostgreSQL goes away ("Heartbeat failed"), leaving its restart to a supervisor;
`restart: on-failure` is that supervisor here, and it was back about 30 s after PostgreSQL.
After the transactor starts, a new peer is refused for about 10 s more (`Error
communicating with HOST 0.0.0.0 or ALT_HOST localhost on PORT 4337`): Kura started then
stops with that line and exit 1; started again, it connects.

The address is the one Datomic's `get-database-names` takes, with `*` where the database
name goes; Kura puts each tenant's database name in its place. As used against
`docker/sql.yaml` (`config/pro-sql.edn`, from the host), and for the dev transactor:

```
datomic:sql://*?jdbc:postgresql://localhost:5433/datomic?user=datomic&password=<password, percent-encoded once>
datomic:dev://<host>:<port>/*?password=<password>
```

The address is a secret: the configuration reads it with `#kura/secret-from-env`, and Kura
hides it, and the password in it, from what it prints. **On PostgreSQL, percent-encode
the password once**, as `jq -rR @uri` or Java's `URLEncoder` does (a space as `%20` or
`+`). Tried on 2026-12-13 with a throwaway role whose password held one of `& # % + @ : /
? = ; ' " \ ! $ ~ *` or a space, and with all of them at once: encoded once, every one
connects; encoded twice, none does; raw, `&` cuts the password, `%` and `+` are decoded,
and `#` cuts the address (`No suitable driver`), while the others happen to pass raw.
Kura refuses at start a `:uri` holding a raw `#`, with one line; any other mistake it
cannot tell from a password meant so, and it shows as `password authentication failed`.
A password of letters, digits and `- . _ ~` needs no encoding anywhere. For the dev
transactor the configuration may instead give `:host`,
`:port` and `:password` (as `config/pro.edn` does); then the password may hold only
letters, digits and `- . _ ~`. Datomic's dev address cannot carry `&`, `#`, `%` or a
space, raw or percent-encoded (tried on 1.0.7745), so Kura refuses such a password at
start with one line.

**Backup and restore, per tenant database.** Datomic's own tools, with the tenant's
database name in the address. On the dev transactor, in its container:

```sh
docker exec kura-transactor bin/datomic backup-db "datomic:dev://localhost:4334/<db>?password=kura-dev" file:/backup/<db>
docker exec kura-transactor bin/datomic restore-db file:/backup/<db> "datomic:dev://localhost:4334/<new-db>?password=kura-dev"
```

On PostgreSQL, the same in the transactor of `docker/sql.yaml`, which reaches PostgreSQL
as `postgres:5432` (its dev-only password, as in `config/pro-sql.edn`):

```sh
docker exec kura-transactor-sql bin/datomic backup-db "datomic:sql://<db>?jdbc:postgresql://postgres:5432/datomic?user=datomic&password=kura-dev-sql" file:/backup/<db>
```

and `restore-db file:/backup/<db> <address with <new-db>>` the same way. Elsewhere, the
same `bin/datomic backup-db <address> <backup-uri>` from Datomic's distribution, with the
address written as above and the database name for `*`; keep the password out of shell
history. A backup is incremental and runs against a live system. Restore needs the peers
stopped, Kura included. Restore was checked only into emptied storage under a new name,
dev and PostgreSQL (`docker/durability.sh`, `docker/durability.sh sql`), not over a live
database.

**When the storage cannot be reached.** Measured on 2026-12-13 with the tenant command,
whose JVM takes about 4 s to start: PostgreSQL stopped, an unknown host or a wrong
password, 13 s, of which about 9 s are the peer's retries, each logged by the JDBC pool
on stderr (22 stack traces, about 1,000 lines), then Kura's one line, `No Datomic storage
reached at the configured :uri: org.postgresql.util.PSQLException: ...`, and exit 1. A
host that never answers, 53 s; with the driver's `connectTimeout=2` added to the `:uri`
(`...:5433/datomic?connectTimeout=2&user=...`), 15 s. The transactor stopped, 4 s and one
line. In a running service, each request while PostgreSQL was stopped took 10.5 s and
failed; reads went on while only the transactor was stopped; after either came back the
answers were the same.

**Creating a tenant.** `clojure -J-Dkura.config=production -M:pro:tenant <name>`: 2 to 32
lowercase letters, digits and hyphens, starting with a letter. One line and exit 0 for
created or already there; one line on stderr and exit 1 for a refused name or a store
it cannot reach. Then register the tenant's backend with your issuer, with the tenant in
the claim the configuration names, and record its first rules over HTTP (see "A new
tenant, on a store that lasts" in [docs/walkthrough.md](docs/walkthrough.md)).

**Not tried.**

- A managed PostgreSQL, TLS between the parts, a standby transactor; a PostgreSQL major
  other than 18; storage other than dev and PostgreSQL; a transactor's `sql-password`
  other than letters, digits and `-`.
- More than one Kura process on a store, but for the `tenant` command beside the service.
- Docker Desktop, macOS and Windows: everything ran on Linux with Docker Engine.
- What Kura hides from its output has holes: libraries that log through
  `java.util.logging` (Datomic's JDBC pool printed connection failures to stderr; none named
  a secret in the cases tried, among them on PostgreSQL a wrong password, PostgreSQL
  stopped, the transactor stopped, an unknown host), a cut-off piece of a secret printed without `password=`
  before it, and a very short secret, which is hidden wherever its characters appear.
- An issuer other than the dev Hydra, a proxy, scheduled backups, monitoring.

## How you ask

One call answers "what is left to settle for this month, as known on this date" for
customer `"c1"`: the result is what remains to settle against what was already issued,
with the invoice as known then under `[:because :invoice]`. `start` and `known-on` are
`java.time.LocalDate`; `core` is `kura.core`.

```clojure
(core/owed-as-known ledger "c1" {:start start :end (.plusMonths start 1)} known-on)
```

`ledger` is a tenant's ledger, `(core/create-tenant! tenants "acme")`, or a new, empty one
from `(kura.system/ledger)`. Facts are
recorded as maps in billing terms, as in
`(core/record! ledger recorded-on [{:fact :plan-change :customer "c1" :plan :pro :from date}])`,
and `(core/issue! ledger recorded-on "c1" period)` computes and records in one step.

An explanation, read back from an issued credit (demo step 7, lines elided):

```
   Issued 2026-09-13, settled as carry-credit:
     the invoice as known then 4,535 - 7,161 already issued = -2,626 yen
     ...
     pro     9 days   1,953
       plan change: pro from 2026-07-11, recorded 2026-07-20
       price: 6,510 a month (exclusive) from 2026-09-01, recorded 2026-08-20
     ...
     for the whole invoice:
       tax rate: 10% from 2026-01-01, recorded 2026-06-15
       rounding: half-up, per-line (the default: no rounding rule recorded)
       on overpayment (pro): carry-credit from 2026-01-01, recorded 2026-06-15
```

## The billing model

- Plans are paid in advance. A period is issued at its start.
- A mid-period plan change is prorated by day: monthly price × days ÷ days in the
  period.
- Prices, the tax rate and the rounding rule are those in force on the period's first
  day, so a price change applies from the next period.
- An upgrade yields the difference as a positive adjustment; issuing it charges it.
- Each plan has an overpayment policy: refund, or carry as credit to later invoices. An
  overpayment, as after a downgrade, follows the policy of the plan the period was
  paid under: the plan in force on its first day.
- A cancellation, for a customer request or a policy violation (both bill the same),
  keeps the paid period whole: no refund, no credit. Periods that start on or after it
  are not charged. It is final for the customer's id unless withdrawn: one recorded by
  mistake, or taken back with no gap, is withdrawn and counts for nothing from then on. A
  customer who returns after a gap is signed up again, under a new id, since a withdrawal
  would bill the gap.

## Two kinds of change

- A **correction** gives an attribute of the same entity a new value. Datomic keeps the
  old one, so the ledger as known earlier still answers with it. In `one-customer-story`
  (`test/integration/kura/slice_test.clj`) the Pro price is corrected from 6,200 to
  5,890. Demo step 4 corrects a mis-entered price.
- A **new rule** is a new entity with a later effective date. In `one-customer-story`,
  a Pro price of 6,510 from 1 December leaves November alone.

## Design decisions

**1. Two time axes, effective time modelled by hand.** Recorded time is Datomic's
transaction time. Effective time is an ordinary attribute (`.../effective-from`). Datomic
suits this because "as known on date Y" is one `as-of` call. The costs:

- Choosing the rule in force on a date is our code, run over every row of a kind.
- The caller sets recorded time through `core/record!` and `core/issue!`. Datomic
  refuses a transaction time later than the machine's clock, or earlier than the
  previous transaction, and the adapter refuses both first with a plain message. Two
  recordings on the same date are accepted. So stories must be dated in the past, in
  increasing order. The demo and tests carry fixed 2026 dates, so they need a machine
  clock later than those.
- Creating a tenant installs the schema with an early date. A plain transaction would
  stamp it with today, and every earlier recording would be refused.
- Dates are UTC midnight, and the service's day is UTC. Time zones are not handled.

**2. A pure core and one storage namespace.** `kura.core.owed` turns plain maps into an
invoice or an adjustment, with no database and no clock. `kura.adapter.datomic` holds
every query and write, and its two bindings (`datomic-local`, `datomic-pro`) are the
only namespaces that require Datomic (a test enforces it). `kura.core` reaches it through
the `Ledger` protocol in `kura.port`: reads return plain maps, writes take facts as maps
in billing terms, and a correction is the same fact recorded again with the same key. So
the core is tested without a database, as in `credit-is-applied-after-tax-up-to-the-charge`
in `test/unit/kura/owed_test.cljc`. The cost: Datomic entity ids still show, as opaque
`:id` values in what the ledger returns.

**3. Rules as data, formulas as code chosen by data.** Prices, the tax rate and each
plan's overpayment policy are data with effective dates. So are three choices: the
rounding mode (one of four), the tax level (tax rounded per line or per invoice), and
each price's tax treatment (added on top, or included). A change needs no code change,
and a past period keeps the rule of its time. The formulas stayed code, selected by
data (the rounding modes in `to-yen` and a `case` in `owed.cljc`). The cost: a new formula needs a code
change, and a new choice a change to the fact shapes in `port.clj`. Look at
`test/integration/kura/rounding_test.clj`.

**4. What was issued is the record.** Recomputing reproduces an old invoice only while
the code is unchanged, so what was actually charged is stored. `issue!` stores the
amounts, the lines and the rounding mode and tax level used, as values. It stores
references to the facts and rules behind them (the policy, cancellation, discount and
rounding rule only when one applied). The adapter's `issued` reads the referenced facts back as of the
issuing transaction, so nothing is copied and the explanation survives later
corrections. The costs:

- A change in calculation logic shows up as adjustments on past periods, unless it is
  given an effective date.
- The explanation's facts are as issued, but shaped by today's reader code.

ARCHITECTURE.md, "Critical points", lists the rest. Look at
`an-issued-amount-reads-back-as-issued` in `test/integration/kura/issued_test.clj`.

**5. Credit is read off issued facts; no balance is stored.** An issued fact says how it
was settled (`:charge`, `:refund`, `:carry-credit`, or `:none` for a record of zero, such
as a free period) and how much credit it used.
The adapter's `credits` lists the entries and `owed/adjustment` sums them, so the balance
reproduces as known on any date. The costs:

- An adjustment needs the customer's credit entries from every period.
- Credit is used up only when an adjustment is issued; until then, two periods asked
  about on the same date are each offered the whole balance.
- `issue!` records only what it computes itself, as known on its recorded date, so an
  adjustment computed before a later recording cannot be issued.

Look at `a-carried-credit-reduces-later-charges` in
`test/integration/kura/credit_test.clj`.

**6. A missing attribute only means "recorded before it existed".** New facts write
every attribute that applies. An old fact without one has a fixed reading: a price
without a tax treatment is exclusive; an issued fact without a settlement neither made
nor used credit. The deliberate exception: with no rounding rule recorded, a default in
code applies (half up, per line), and the invoice's `:because` says so. The cost:
readers carry the old shapes for good. Look at
`an-issued-fact-from-before-still-reads-back` in `test/integration/kura/adapter/datomic_test.clj`.

**7. Testing in three layers.** Hand-written reference tests; seeded stories checked
against an answer key computed without `kura.core` or the ledger
(`code-matches-the-answer-key` in `test/integration/kura/answer_key_test.clj`); and
test.check properties. The cost: every new rule needs answer-key logic too.

**8. One source of billing arithmetic for the server and the browser.** The invoice and
the customer's months (`kura.core.owed`, `kura.core.calendar`) are `.cljc` files that the
JVM and ClojureScript both compile. The operator's page works out the months itself and
the invoice again from the reasons the server gave, and shows that its total agrees; the
same tests run on the JVM and on Node (`kura.calendar-test`, `kura.owed-test`). Two
things had to give: ClojureScript has no ratios, so an exact amount is an integer
numerator over a denominator, rounded once by `to-yen` as `BigDecimal` did
(`integer-rounding-is-big-decimals`); and a day is a `LocalDate` on the JVM and an ISO
string in JavaScript, both compared in date order, with the few date functions the core
needs written for each. The cost: the shared code may use nothing from either platform but
`kura.core.calendar`.

**9. The renewal is a workflow written as data.** Renewing a customer, collecting what was
issued and retrying a decline are one value in `kura.core.renewal`, steps with an action
each and the next step for each outcome; `kura.core.workflow` runs any such value and keeps
no state. Every action reads where things stand from the ledger, so a run stopped at any
step resumes by running again, and running twice on a day issues and charges nothing
twice. The one thing beside the data: a step that talks to the outside records a key
before the call, which the payment port answers as the first time when asked again. The
retry days are a tenant's rule, so a new schedule needs no code. Checked by stopping a run
before each of its steps in turn and running it again on the same store
(`kura.renewal-test`). The cost: a step's action must find its own progress in the ledger,
so each new step needs a fact that says it happened.

## Limits and what is not built

- Worked examples, not tax compliance. Money is whole yen. One tax rate per period, by
  decision: a rate that takes effect mid-period applies from the next period
  (`a-mid-period-rate-applies-from-the-next-period` in
  `test/integration/kura/tax_change_test.clj`).
- Synthetic data, in memory by default. Over HTTP, a database per tenant, opened by an
  access token that names the tenant and grants scopes: reading what is owed, signing a
  customer up, recording later facts about a customer, recording tenant-wide rules
  (prices, tax rates), issuing, and reading a customer's history and the rules'. Not over HTTP: creating a tenant (a command,
  `clojure -M:tenant`) and TLS. No real payment: the payment port's only adapter is a
  simulated gateway. Only a sign-up takes an `Idempotency-Key`: sent
  again under it, it is answered as the first time; without one, a sign-up retried after
  a lost answer makes a second customer. No other write takes a key; an issue sent again
  finds nothing left to settle (409). One Kura process per store: two writers are kept
  apart by a lock inside the process, and a second process would renew too. Renewal runs
  hourly, not at midnight. Collection goes to a simulated gateway only, which forgets its
  keys when the process stops; the dev gateway pays everything, so a decline is seen in
  the tests only. A retry rule that takes effect after a payment's first decline does not
  apply to that payment. A declined amount stays due on record (no write-off, no
  suspension), and nothing tells anyone that a month was issued, collected or cancelled.
  Kura only checks tokens; running the identity provider and registering callers is the
  provider's work.
- The operator's page reads only, one customer at a time by its id: Kura keeps no names, so
  there is nothing to search by, and no list of customers is served. It signs in only through the dev Hydra, whose login app accepts anyone who reaches
  127.0.0.1; a production sign-in is not built. Its token stays in the tab's
  `sessionStorage` until the tab closes or the operator signs out. It finds the
  customer's anchor day from its history's plan changes; when a plan change earlier than
  all others was recorded after the first issue, the API refuses the month (400) and the
  page shows why.
- Not built, by decision: usage-based pricing (plans are fixed-price), fixed-amount
  discounts and trials counted in days (not planned: the project ended after stage 3).
- Refused on write: an unknown fact or choice, a missing or unknown key; a fact about a
  customer or plan change not on record; a sign-up or plan change to a plan with no price
  in force on its first day, or a move of a plan change to a day its plan has none; a
  cancellation that would empty a period already issued; a plan change, or either day of a
  move, on or after a cancellation, and a cancellation on or before a plan change; a
  withdrawal of a cancellation not on record; in a list written by code, a fact naming
  the natural key of an earlier fact in the list unless the two are equal (sent as
  separate writes instead); a discount outside 1 to 100 percent, ending on or before its first day, or changing the
  discount of a period already issued; a recorded date out of order or in the future.

## Where to read next

`PRODUCT.md`, `ARCHITECTURE.md`, then `src/kura/core/owed.cljc`, `src/kura/core.clj`,
`src/kura/port.clj`, `src/kura/adapter/datomic.clj`, `test/integration/kura/slice_test.clj`,
`demo/kura/demo.clj` and `src/kura/adapter/http.clj`; for tenants,
`src/kura/adapter/datomic_local.clj` and `datomic_pro.clj`; for access tokens,
`src/kura/adapter/jwt.clj`; for the renewal, collection and retries,
`src/kura/core/renewal.clj`, `src/kura/core/workflow.clj` and `src/kura/core/collection.clj`;
for the operator's page, `src/kura/browser/operator.cljs` and
`src/kura/browser/account.cljs` and `src/kura/core/calendar.cljc`; for the HTTP service walked
by hand with curl, the whole cycle and a new tenant, `docs/walkthrough.md`.

## License

MIT; see `LICENSE`.
