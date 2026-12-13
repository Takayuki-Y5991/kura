# Kura

Kura is a subscription billing ledger written in Clojure on Datomic. Every fact and
every rule is immutable and dated twice: when it took effect, and when it was recorded.
Nothing is deleted: a correction adds a new value, and the old one stays readable. You
can ask what a customer should have been charged for any period, as the ledger knew it
on any date, and get the reasons with the answer.

It is a pure core (`kura.core.owed`, `kura.core`), a port (`kura.port`), a Datomic
adapter (`kura.adapter.datomic`), three HTTP routes that read and record a tenant's
ledger (`kura.adapter.http`) behind an access-token check (`kura.adapter.jwt`), their
tests and a demo, built to show what
Clojure and Datomic do well. It is not for real billing.

## Run it

Requires a JDK and the Clojure CLI; developed with JDK 21 and CLI 1.12. Datomic Local
runs in-process, in memory. Trying the service with a token, below, also needs Docker,
curl and jq.

```sh
clojure -M:test    # all tests, about 30 seconds; it ends with:
                   # Ran 164 tests containing 2240 assertions.
                   # 0 failures, 0 errors.
clojure -M:demo    # one customer's story, about 80 lines
```

The same tests on Datomic Pro, the storage chosen for stage 2, need Docker:

```sh
docker compose -f docker/compose.yaml up -d --build   # the transactor; the first build downloads Datomic
clojure -M:test:pro    # the same tests, each tenant in a new database, deleted at the end
docker/durability.sh   # restart and backup/restore check; deletes every database on the transactor
docker compose -f docker/compose.yaml stop
```

`config/pro.edn` holds the dev-only password of the transactor. A real deployment reads
its secrets from the environment; see "Running Kura" below.

The service keeps the ledger over HTTP for two dev tenants, each a database of its own
with a customer and a story recorded at start (add `:pro` to run it on the transactor).
`acme` has the demo's story; `birch` has a shorter one. A tenant's backend reads what a
customer owes, signs a customer up, and records later facts: a plan change, a moved plan
change, a cancellation or a discount. A request must carry an OAuth 2.0 access token, a
JWT whose `tenant` claim names one tenant and whose `scope` claim says what it may do;
Kura checks it and answers for that tenant only. No path names a tenant. In development
the tokens come from Ory Hydra in Docker, which keeps everything in memory, so its
clients are gone when it restarts. Hydra writes the tenant claim through a token hook
that `clojure -M:serve` starts beside the service (`demo/kura/token_hook.clj`, dev
tooling): it reads the tenant from the client's metadata, which only Hydra's admin sets.
Hydra calls the hook with a shared key that you draw for the session; it is never
written down. Tried on Linux with Docker Engine (2026-12-13) and, for issue 18's read
route, with Docker Desktop for Linux; macOS and Windows are untested.

```sh
export KURA_HOOK_KEY=$(head -c 32 /dev/urandom | base64)   # the hook's key, for both below
docker compose -f docker/hydra.yaml up -d   # the dev token issuer, on localhost:4444
clojure -M:serve   # Serving on port 8080 - Ctrl-C to stop; in another shell:

# the admin registers acme's backend: its tenant in the metadata, the scopes it may have;
# Hydra draws its secret. One client here, to read clearly: each step below asks for a token
# with only the scopes it needs. A tenant would rather give the terms (ledger:rules) to the
# people who set prices, and issuing (ledger:issue) to its billing run, each a client of its own.
secret=$(docker exec kura-hydra hydra create client --endpoint http://127.0.0.1:4445 \
  --id acme-backend --grant-type client_credentials --audience kura \
  --scope ledger:write --scope ledger:backdate --scope ledger:issue --scope ledger:rules \
  --metadata '{"tenant":"acme"}' --format json | jq -r .client_secret)
# what acme's backend does: trade the client's id and secret for an access token
token() { curl -s -u "acme-backend:$secret" -d grant_type=client_credentials -d audience=kura \
  ${1:+-d "scope=$1"} http://localhost:4444/oauth2/token | jq -r .access_token; }
writer=$(token ledger:write); backdater=$(token "ledger:write ledger:backdate"); reader=$(token)
claims='split(".")[1] | gsub("-";"+") | gsub("_";"/") | @base64d | fromjson'   # a JWT's payload
echo "$writer" | jq -cR "$claims | {tenant, sub, scope, aud, iss}"
# {"tenant":"acme","sub":"acme-backend","scope":"ledger:write","aud":["kura"],"iss":"http://localhost:4444/"}

today=$(date -u +%F); next=$(date -u -d "$today +1 month" +%F)   # the service's today is UTC's
# a sign-up under an Idempotency-Key, the backend's own name for this sign-up, so that it can
# be sent again when the answer is lost
key="signup-$(date +%s)"
signup() { curl -s -w ' (HTTP %{http_code})\n' -H "Authorization: Bearer $writer" -H "Idempotency-Key: $key" \
  -d "$1" http://localhost:8080/customers; }
signup "{\"plan\":\"basic\",\"from\":\"$today\"}"
# {"customer-id":"cus_01M9PGC4NVKN45Q93FKBZVD578","recorded-on":"2026-12-13"} (HTTP 201)
signup "{\"plan\":\"basic\",\"from\":\"$today\"}"   # sent again: the same customer
# {"customer-id":"cus_01M9PGC4NVKN45Q93FKBZVD578","recorded-on":"2026-12-13"} (HTTP 201)
signup "{\"plan\":\"pro\",\"from\":\"$today\"}"     # the same key for another sign-up
# {"error":"Refused {:plan :pro, :from 2026-12-13}: the idempotency key was used for another sign-up, {:plan :basic, :from 2026-12-13}; send a new key for a new sign-up"} (HTTP 409)
id=$(curl -s -H "Authorization: Bearer $writer" -H "Idempotency-Key: $key" -d "{\"plan\":\"basic\",\"from\":\"$today\"}" \
  http://localhost:8080/customers | jq -r '."customer-id"'); echo "$id"   # once more, to keep the id
# cus_01M9PGC4NVKN45Q93FKBZVD578
owed="customers/$id/owed?start=$today&end=$next&known-on=$today"
curl -s -H "Authorization: Bearer $reader" "http://localhost:8080/$owed"
# {"subtotal":3100,"tax":310,"total":3410,"action":"charge",...}
curl -s -H "Authorization: Bearer $writer" -d "{\"fact\":\"plan-change\",\"plan\":\"pro\",\"from\":\"$today\"}" \
  "http://localhost:8080/customers/$id/facts"
# {"recorded-on":"2026-12-13","fact":{"fact":"plan-change","plan":"pro",...}}   (HTTP 200)
curl -s -H "Authorization: Bearer $reader" "http://localhost:8080/$owed"
# {"subtotal":6510,"tax":651,"total":7161,"action":"charge",...}
# who recorded what owed used: the token's sub, here the client's id; the plan change from today
# corrected the sign-up's plan. The dev data's price was recorded by code, so by no one (null)
curl -s -H "Authorization: Bearer $reader" "http://localhost:8080/$owed" \
  | jq -c '.because.invoice.lines[0].because | map_values({recorded, "recorded-by"})'
# {"plan-change":{"recorded":"2026-12-13","recorded-by":"acme-backend"},"price":{"recorded":"2026-08-20","recorded-by":null}}

# the billing cycle: a month from the day the backend chooses, here the sign-up day ten days ago
issuer=$(token ledger:issue)   # issuing needs ledger:issue, and only it
start=$(date -u -d "$today -10 days" +%F); end=$(date -u -d "$start +1 month" +%F)
id2=$(curl -s -H "Authorization: Bearer $backdater" -d "{\"plan\":\"basic\",\"from\":\"$start\"}" \
  http://localhost:8080/customers | jq -r '."customer-id"')
owed2="customers/$id2/owed?start=$start&end=$end&known-on=$today"
issue() { local r; r=$(curl -s -w '\n%{http_code}' -H "Authorization: Bearer ${3:-$issuer}" \
  -d "{\"start\":\"$1\",\"end\":\"$2\"}" "http://localhost:8080/customers/$id2/issued")
  echo "$(head -n1 <<<"$r" | jq -c '.error // {"recorded-on": ."recorded-on", action: .issued.action, total: .issued.total}') (HTTP $(tail -n1 <<<"$r"))"; }
issue "$start" "$end"
# {"recorded-on":"2026-12-13","action":"charge","total":3410} (HTTP 201)
curl -s -H "Authorization: Bearer $backdater" \
  -d "{\"fact\":\"plan-change\",\"plan\":\"pro\",\"from\":\"$(date -u -d "$today -5 days" +%F)\"}" \
  "http://localhost:8080/customers/$id2/facts" > /dev/null   # Pro since five days ago, recorded today
curl -s -H "Authorization: Bearer $reader" "http://localhost:8080/$owed2" | jq -c '{action, subtotal, total}'
# {"action":"charge","subtotal":2860,"total":3146}   (Pro at 6510 for 26 of the 31 days; the figures depend on the month)
issue "$start" "$end"   # the same period again: the adjustment
# {"recorded-on":"2026-12-13","action":"charge","total":3146} (HTTP 201)
issue "$start" "$end"
# "Nothing to issue: cus_...'s period from 2026-12-03 is settled as known on 2026-12-13" (HTTP 409)
issue "$(date -u -d "$start +5 days" +%F)" "$(date -u -d "$start +5 days +1 month" +%F)"   # overlaps it
# "Refused the period from 2026-12-08 to 2027-01-08 for cus_...: it overlaps the period from 2026-12-03 already issued" (HTTP 409)
issue "$start" "$(date -u -d "$start +45 days" +%F)"   # not one month
# "Refused {:start 2026-12-03, :end 2027-01-17}: a period is {:start :end}, one whole month from any day, ..." (HTTP 400)
issue "$end" "$(date -u -d "$end +1 month" +%F)" "$backdater"   # without ledger:issue
# "the caller lacks the scope ledger:issue to issue on 2026-12-13" (HTTP 403)

# terms: a new plan, priced over HTTP; a rule needs ledger:rules, and ledger:backdate when it
# takes effect before today. The dev tenants start with rules, so this prices a plan of its own
ruler=$(token "ledger:rules ledger:backdate")
rule() { local r; r=$(curl -s -w '\n%{http_code}' -H "Authorization: Bearer ${2:-$ruler}" -d "$1" http://localhost:8080/rules)
  echo "$(head -n1 <<<"$r" | jq -c '.error // .rule') (HTTP $(tail -n1 <<<"$r"))"; }
team() { echo "{\"fact\":\"price\",\"plan\":\"team\",\"yen\":$1,\"from\":\"$2\",\"tax-treatment\":\"exclusive\"}"; }
rule "$(team 9000 "$start")"
# {"fact":"price","plan":"team","yen":9000,"from":"2026-12-03","tax-treatment":"exclusive"} (HTTP 200)
id3=$(curl -s -H "Authorization: Bearer $backdater" -d "{\"plan\":\"team\",\"from\":\"$start\"}" \
  http://localhost:8080/customers | jq -r '."customer-id"')
owed3() { curl -s -H "Authorization: Bearer $reader" \
  "http://localhost:8080/customers/$id3/owed?start=$1&end=$2&known-on=$today" | jq -c '.error // {action, total}'; }
owed3 "$start" "$end"
# {"action":"charge","total":9900}
curl -s -H "Authorization: Bearer $issuer" -d "{\"start\":\"$start\",\"end\":\"$end\"}" \
  "http://localhost:8080/customers/$id3/issued" | jq -c '{action: .issued.action, total: .issued.total}'
# {"action":"charge","total":9900}
rule "$(team 9500 "$end")" > /dev/null   # a rise from the next period
owed3 "$start" "$end"; owed3 "$end" "$(date -u -d "$end +1 month" +%F)"
# {"action":"none","total":0}      the period issued stays as it was
# {"action":"charge","total":10450}
rule "$(team 9200 "$start")" > /dev/null   # mis-entered: corrected from the same day, so it corrects 9000
owed3 "$start" "$end"
# {"action":"charge","total":220}  an adjustment on the period already issued, which can be issued
rule "$(team 9200 "$start")" "$writer"
# "the caller lacks the scope ledger:backdate and ledger:rules to record this rule on 2026-12-13" (HTTP 403)
rule "$(team -1 "$today")"
# "Refused {:fact :price, ...}: {:yen [\"should be a whole number of yen from 0 to 1,000,000,000\"]}; ..." (HTTP 400)
curl -s -w ' (HTTP %{http_code})\n' -H "Authorization: Bearer $writer" \
  -d "{\"plan\":\"unpriced\",\"from\":\"$today\"}" http://localhost:8080/customers   # a plan with no price
# {"error":"Refused {:plan :unpriced, ...}: No price for plan :unpriced is in force on 2026-12-13; record one taking effect on or before it first"} (HTTP 409)
early=$(date -u -d "$start -5 days" +%F)   # a period that starts before team's price does
curl -s -w ' (HTTP %{http_code})\n' -H "Authorization: Bearer $reader" \
  "http://localhost:8080/customers/$id3/owed?start=$early&end=$(date -u -d "$early +1 month" +%F)&known-on=$today"
# {"error":"No price for plan :team is in force on 2026-11-28; record one taking effect on or before it first"} (HTTP 409)

# a token without ledger:write reads but does not record
curl -i -H "Authorization: Bearer $reader" -d "{\"plan\":\"basic\",\"from\":\"$today\"}" http://localhost:8080/customers
# HTTP/1.1 403 Forbidden
# {"error":"the caller lacks the scope ledger:write to record this fact on 2026-12-13"}
# a fact reaching before today needs ledger:backdate as well
yesterday=$(date -u -d yesterday +%F)
curl -i -H "Authorization: Bearer $writer" -d "{\"fact\":\"cancellation\",\"from\":\"$yesterday\",\"reason\":\"customer-request\"}" \
  "http://localhost:8080/customers/$id/facts"
# HTTP/1.1 403 Forbidden
# {"error":"the caller lacks the scope ledger:backdate to record this fact on 2026-12-13"}
# a fact that contradicts the record: acme's demo customer has July to October issued
curl -i -H "Authorization: Bearer $backdater" \
  -d '{"fact":"cancellation","from":"2026-07-01","reason":"customer-request"}' \
  http://localhost:8080/customers/cus_01JF3Q8Z7M2N4P6R8T0V2W4X6Y/facts
# HTTP/1.1 409 Conflict
# {"error":"Refused {:fact :cancellation, ...}: periods from (2026-07-01 2026-08-01 ...) are already issued to ..."}
curl -i "http://localhost:8080/$owed"
# HTTP/1.1 401 Unauthorized, WWW-Authenticate: Bearer
# {"error":"a Bearer access token is required"}

# acme's client cannot get a token for birch, however it asks, nor a scope it was not given
curl -s -u "acme-backend:$secret" -d grant_type=client_credentials -d audience=kura \
  -d tenant=birch http://localhost:4444/oauth2/token | jq -r .access_token | jq -cR "$claims | {tenant}"
# {"tenant":"acme"}
curl -s -u "acme-backend:$secret" -d grant_type=client_credentials -d audience=kura \
  -d scope=tenant:birch http://localhost:4444/oauth2/token | jq -r .error
# invalid_scope

# the hook answers only Hydra, which sends the key
docker exec kura-hydra wget -q -O- --post-data '{}' http://host.docker.internal:4446/token-hook
# wget: server returned error: HTTP/1.1 401 Unauthorized
```

A tenant's terms are rules posted to `/rules`, each with the day it takes effect: a price
per plan (0 to 1,000,000,000 whole yen a month), a tax rate (0 to 100 percent), an
overpayment policy per plan and a rounding rule. A rule with the same plan and day, or
the same day for a tax rate or rounding rule, corrects the one on record; one corrected
for a day already billed shows as an adjustment to issue. A plan name is 1 to 32
lowercase letters, digits and hyphens, starting with a letter, wherever it appears. A
customer is signed up on a plan, or changed or moved onto one, only from a day its price
is in force (409 otherwise, naming the plan and the day). A period whose first day has
no price in force for a plan it bills, such as one starting before the customer's first
day, or a ledger with no tax rate, is 409 on `owed` and issuing, the message naming
what to record. Rules are not read back; `owed`
shows under `because` the ones it used.

Every write keeps who made it: the token's `sub` claim, which for a client credentials
token is the client's id (`acme-backend` above). `owed` shows it as `recorded-by` beside
`recorded` on each fact and rule under `because`, and on each issued entry; a
correction shows who corrected, and what was issued keeps who issued it. The dev data,
recorded by code at start, shows no `recorded-by`. A token without a `sub` of 1 to 255
printable ASCII characters is 401. The service prints one line of JSON per request on
standard output, beside "Serving on port 8080", never with the token, the body or the
`Idempotency-Key`:

```
{"at":"2026-12-13T08:01:02.345Z","method":"POST","route":"/customers","path":"/customers","tenant":"acme","caller":"acme-backend","status":201,"ms":12}
```

The billing cycle is a month from the day the backend chooses, normally the sign-up day:
12 March to 12 April, then 12 April to 12 May. `owed` and issuing take exactly such a
month, the end the same day of the next month (31 January runs to 28 February), and
anything else is 400. A month that overlaps one already issued to the customer is 409;
the same month again issues what is left to settle, after a correction, or is 409 when
nothing is. Kura does not guard gaps: which day billing starts is the backend's. A
customer signed up on the 29th to 31st moves to the 28th after a short month (31
January to 28 February, then 28 February to 28 March) and stays there.

The service's day is UTC: every write is recorded on today in UTC, by the server's
clock, never a date from the request. Until 09:00 Tokyo time the service's today is a
Tokyo caller's yesterday, and "before today", which needs `ledger:backdate`, is judged in
UTC. A move needs it when either its `from` or its `to` is before today. A sign-up sent again
under its `Idempotency-Key` needs only `ledger:write`, even once its first day is before
today. A body is a JSON
object of at most 16,384 bytes, whatever its content type (`curl -d` sends it as a form;
that is fine). The token opens acme only, and a token whose tenant this service does not
have is 403. A token that is malformed, expired, signed by another key, from another
issuer or for another audience is 401, and so is one without a `tenant` claim that is
one non-empty string. A client whose metadata names no tenant gets no token from Hydra
(`access_denied`), and neither does any client while the hook is not running or Hydra
and the hook have different keys. To work on birch, create a client with the metadata
`{"tenant":"birch"}` the same way; its customer is `cus_01JF3QA5K9D7G2H4B6C8E0S1TZ`,
with Basic for 14 days and Pro for 17 in October
(`start=2026-10-01&end=2026-11-01&known-on=2026-11-10`, 5,280). A customer id that is
not `cus_` and a ULID is 400; a customer not on record is 404. The routes, their JSON
form and every status are in `ARCHITECTURE.md` under "HTTP"; the scopes, the choice of
means, the options not taken and what a real deployment must supply, under
"Authentication".

What the service trusts, the issuer, its key set URL and the audience `kura`, is in
each file under `config/` under `:kura.adapter.jwt/verifier`, and the
claim's name `tenant` under `:kura.adapter.jwt/tenant-claim`; the dev Hydra names the
claim once more in `docker/hydra.yaml`, where it is also told to write the granted
scopes as one `scope` string (`STRATEGIES_JWT_SCOPE_CLAIM`; its default is a list under
`scp`, which Kura does not read). No secret is in the repository: Hydra draws its
own system secret on each start and each client's secret when the client is created, and
the hook's key is the one you drew. Hydra has a compose file of its own, so the
transactor's commands above need no key. The hook listens on the address Hydra's
container reaches the host by: on Linux the `docker0` bridge (172.17.0.1 here), not the
local network or loopback; where there is no `docker0`, loopback. Docker Desktop forwards
`host.docker.internal` to the host's loopback, so on a Linux host that has both and
runs Hydra on Docker Desktop, run `clojure -M:serve` with `KURA_HOOK_HOST=127.0.0.1`; with
Docker Engine, as here, leave it unset. Stop Hydra with `docker compose -f docker/hydra.yaml stop`.

### A new tenant, on a store that lasts

The two dev tenants exist because code records them at start. An operator takes on a
tenant with a command, `clojure -M:tenant <name>`, which creates it in the store the
configuration names, empty, and says so in one line. Both stores above are gone when
their process stops, so the command refuses them. `config/pro-kept.edn` names one that
lasts: the databases under the prefix `kura-kept-` on the dev transactor, kept in its
Docker volume until deleted by hand. It has no dev data, so the service starts on it
with only the tenants created so far, and as often as you like. The system property
`kura.config` chooses the file. Walked on 2026-12-13, Linux, Docker Engine:

```sh
docker compose -f docker/compose.yaml up -d   # the transactor
export KURA_HOOK_KEY=$(head -c 32 /dev/urandom | base64)
docker compose -f docker/hydra.yaml up -d
clojure -J-Dkura.config=pro-kept -M:pro:serve   # Serving on port 8080; in another shell:

# 1. the operator creates the tenant: one line, exit 0, and the running service answers for it
clojure -J-Dkura.config=pro-kept -M:pro:tenant fern
# Created tenant fern
clojure -J-Dkura.config=pro-kept -M:pro:tenant fern    # again: nothing changes, exit 0
# Tenant fern already exists
clojure -J-Dkura.config=pro-kept -M:pro:tenant Fern    # on stderr, exit 1, nothing created
# Refused tenant "Fern": a tenant's name should be 2 to 32 lowercase letters, digits or hyphens, ...
clojure -M:tenant fern                                  # the in-memory store: on stderr, exit 1
# Refused: the configured store does not outlast this command (it is in memory, or deleted at exit), ...

# 2. the issuer's admin registers fern's backend, the tenant in the client's metadata
secret=$(docker exec kura-hydra hydra create client --endpoint http://127.0.0.1:4445 \
  --id fern-backend --grant-type client_credentials --audience kura \
  --scope ledger:write --scope ledger:backdate --scope ledger:issue --scope ledger:rules \
  --metadata '{"tenant":"fern"}' --format json | jq -r .client_secret)
token() { curl -s -u "fern-backend:$secret" -d grant_type=client_credentials -d audience=kura \
  ${1:+-d "scope=$1"} http://localhost:4444/oauth2/token | jq -r .access_token; }

# 3. its first rules: a price and a tax rate from the first of this month, so backdated
today=$(date -u +%F); next=$(date -u -d "$today +1 month" +%F); first=$(date -u +%Y-%m-01)
ruler=$(token "ledger:rules ledger:backdate")
rule() { curl -s -w ' (HTTP %{http_code})\n' -H "Authorization: Bearer $ruler" -d "$1" http://localhost:8080/rules; }
rule "{\"fact\":\"price\",\"plan\":\"basic\",\"yen\":3100,\"from\":\"$first\",\"tax-treatment\":\"exclusive\"}"
# {"recorded-on":"2026-12-13","rule":{"fact":"price","plan":"basic","yen":3100,"from":"2026-12-01",...}} (HTTP 200)
rule "{\"fact\":\"tax-rate\",\"percent\":10,\"from\":\"$first\"}"
# {"recorded-on":"2026-12-13","rule":{"fact":"tax-rate","percent":10,"from":"2026-12-01"}} (HTTP 200)

# 4. its first customer, and what it owes
id=$(curl -s -H "Authorization: Bearer $(token ledger:write)" -H "Idempotency-Key: fern-first" \
  -d "{\"plan\":\"basic\",\"from\":\"$today\"}" http://localhost:8080/customers | jq -r '."customer-id"')
curl -s -H "Authorization: Bearer $(token)" "http://localhost:8080/customers/$id/owed?start=$today&end=$next&known-on=$today" \
  | jq -c '{subtotal, tax, total, action}'
# {"subtotal":3100,"tax":310,"total":3410,"action":"charge"}
```

Stop the service and start it again on the same file: fern and its customer are still
there. Run the command with the same version of Kura as the running service. Starting a
store gives every tenant's database the schema attributes it lacks (see "How a schema
change reaches every tenant" in `ARCHITECTURE.md`), and the command starts the store too,
so a newer command would change the databases of an older service while it runs. The
command writes nothing else to an existing tenant. To start the kept store afresh,
delete its `kura-kept-` databases; `docker/durability.sh` deletes every database on the
transactor.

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
only the store, so it runs under any file; it refuses a store that does not last.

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
production storage named for Kura is PostgreSQL, and Kura has run on it (issue 27,
2026-12-13, Linux, Docker Engine): Datomic Pro 1.0.7745, PostgreSQL 18.7 (the official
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

On it the whole suite passed (164 tests, 104 s, where dev storage took 339 s), a kept
store gave the same answers after PostgreSQL, the transactor and the service were each
restarted, and a tenant's database restored into emptied storage gave the same answers.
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
tenant, on a store that lasts" above).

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
  are not charged.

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
in `test/unit/kura/owed_test.clj`. The cost: Datomic entity ids still show, as opaque
`:id` values in what the ledger returns.

**3. Rules as data, formulas as code chosen by data.** Prices, the tax rate and each
plan's overpayment policy are data with effective dates. So are three choices: the
rounding mode (one of four), the tax level (tax rounded per line or per invoice), and
each price's tax treatment (added on top, or included). A change needs no code change,
and a past period keeps the rule of its time. The formulas stayed code, selected by
data (the `modes` map and a `case` in `owed.clj`). The cost: a new formula needs a code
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

## Limits and what is not built

- Worked examples, not tax compliance. Money is whole yen. One tax rate per period, by
  decision: a rate that takes effect mid-period applies from the next period
  (`a-mid-period-rate-applies-from-the-next-period` in
  `test/integration/kura/tax_change_test.clj`).
- Synthetic data, in memory by default. Over HTTP, a database per tenant, opened by an
  access token that names the tenant and grants scopes: reading what is owed, signing a
  customer up, and recording later facts about a customer. Not over HTTP: tenant-wide
  rules (prices, tax rates), issuing, creating a tenant, TLS or payments. No idempotency
  keys: a sign-up retried after a lost answer makes a second customer. One Kura process
  per store: two writers are kept apart by a lock inside the process. Kura only checks
  tokens; running the identity provider and registering callers is the provider's work.
- Not built, by decision: usage-based pricing (plans are fixed-price). Not built yet: fixed-amount discounts and trials counted in days.
- Refused on write: an unknown fact or choice, a missing or unknown key; a fact about a
  customer or plan change not on record; a cancellation that would empty a period already
  issued; a discount outside 1 to 100 percent, ending on or before its first day, or
  changing the discount of a period already issued; a recorded date out of order or in
  the future. Not checked: that a plan has a
  price, or that a moved plan change stays on its side of a cancellation.

## Where to read next

`PRODUCT.md`, `ARCHITECTURE.md`, then `src/kura/core/owed.clj`, `src/kura/core.clj`,
`src/kura/port.clj`, `src/kura/adapter/datomic.clj`, `test/integration/kura/slice_test.clj`,
`demo/kura/demo.clj` and `src/kura/adapter/http.clj`; for tenants,
`src/kura/adapter/datomic_local.clj` and `datomic_pro.clj`; for access tokens,
`src/kura/adapter/jwt.clj`.

"Kura" is a working title.

## License

MIT; see `LICENSE`.
