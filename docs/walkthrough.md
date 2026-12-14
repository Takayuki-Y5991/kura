# Walking through the service

This walks Kura's HTTP service by hand with curl, the whole cycle: tokens from the dev
issuer, a sign-up and what it owes, issuing a billing cycle, a tenant's terms, a customer's
history and the terms', what the service refuses, a new tenant on a store that lasts, renewal, collection and retries on it, and the operator's page in a browser. The README's
[Try it](../README.md#try-it) is its first steps; the rules these steps show are listed
in the README under [The service's rules](../README.md#the-services-rules).

It needs what the README's tests need (a JDK and the Clojure CLI), and Docker, curl and
jq. Run the commands from the repository's root, in order and in one shell, the service
in another: later steps use the variables and shell functions earlier ones set. The
dates and ids in the answers shown are those of the run written down; yours differ.

## The dev tenants and the token issuer

The service keeps the ledger over HTTP for two dev tenants, each a database of its own
with a customer and a story recorded at start (add `:pro` to run it on the transactor).
`acme` has the demo's story; `birch` has a shorter one. A tenant's backend reads what a
customer owes, signs a customer up, records later facts (a plan change, a moved plan
change, a cancellation, a withdrawn cancellation or a discount), records the tenant's terms (its rules, such as
prices and tax rates) and issues a billing cycle; an auditor reads every write made about a
customer, and every write of the terms. A request must carry an OAuth 2.0
access token, a JWT whose `tenant` claim names one tenant and whose `scope` claim says
what it may do; Kura checks it and answers for that tenant only. No path names a tenant.
In development the tokens come from Ory Hydra in Docker, which keeps everything in
memory, so its clients are gone when it restarts. Hydra writes the tenant claim through a
token hook that `clojure -M:serve` starts beside the service (`demo/kura/token_hook.clj`,
dev tooling): it reads the tenant from the client's metadata, which only Hydra's admin
sets. Hydra calls the hook with a shared key that you draw for the session; it is never
written down. Tried on Linux with Docker Engine (2026-12-13) and, for the route that
reads what is owed, with Docker Desktop for Linux; macOS and Windows are untested.

## Start the issuer and the service

```sh
export KURA_HOOK_KEY=$(head -c 32 /dev/urandom | base64)   # the hook's key, for both below
docker compose -f docker/hydra.yaml up -d   # the dev token issuer, on localhost:4444
clojure -M:serve   # Serving on port 8080 - Ctrl-C to stop; in another shell:
```

## Register acme's backend and get tokens

```sh
# the admin registers acme's backend: its tenant in the metadata, the scopes it may have;
# Hydra draws its secret. One client here, to read clearly: each step below asks for a token
# with only the scopes it needs. A tenant would rather give the terms (ledger:rules) to the
# people who set prices, issuing (ledger:issue) to its billing run and customers' histories
# (ledger:audit) to its auditors, each a client of its own.
secret=$(docker exec kura-hydra hydra create client --endpoint http://127.0.0.1:4445 \
  --id acme-backend --grant-type client_credentials --audience kura \
  --scope ledger:write --scope ledger:backdate --scope ledger:issue --scope ledger:rules \
  --scope ledger:audit --metadata '{"tenant":"acme"}' --format json | jq -r .client_secret)
# what acme's backend does: trade the client's id and secret for an access token
token() { curl -s -u "acme-backend:$secret" -d grant_type=client_credentials -d audience=kura \
  ${1:+-d "scope=$1"} http://localhost:4444/oauth2/token | jq -r .access_token; }
writer=$(token ledger:write); backdater=$(token "ledger:write ledger:backdate"); reader=$(token)
claims='split(".")[1] | gsub("-";"+") | gsub("_";"/") | @base64d | fromjson'   # a JWT's payload
echo "$writer" | jq -cR "$claims | {tenant, sub, scope, aud, iss}"
# {"tenant":"acme","sub":"acme-backend","scope":"ledger:write","aud":["kura"],"iss":"http://localhost:4444/"}
```

## Sign up a customer and read what it owes

```sh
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
```

## Issue a billing cycle

```sh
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
```

## Terms: price a plan

```sh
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
```

## Read a customer's history

Run on 2026-12-13, the keys of each entry reordered for reading.

```sh
# every write made about the first customer, oldest first, in the words of the writes: its
# sign-up, then the plan change from the same day that corrected it, with the plan before.
# It needs ledger:audit, which grants nothing else: it shows who wrote what, and the values
# a correction replaced
auditor=$(token ledger:audit)
curl -s -H "Authorization: Bearer $auditor" "http://localhost:8080/customers/$id/history" | jq -c '.history[]'
# {"fact":"sign-up","plan":"basic","from":"2026-12-13","recorded":"2026-12-13","recorded-by":"acme-backend"}
# {"fact":"plan-change","plan":"pro","from":"2026-12-13","before":{"plan":"basic","from":"2026-12-13"},"recorded":"2026-12-13","recorded-by":"acme-backend"}
curl -s -w ' (HTTP %{http_code})\n' -H "Authorization: Bearer $reader" "http://localhost:8080/customers/$id/history"
# {"error":"the caller lacks the scope ledger:audit to read a customer's history"} (HTTP 403)
```

## Read the terms' history

Run on 2026-12-13 (UTC), the keys of each entry reordered for reading.

```sh
# every write of acme's terms, oldest first, with the same scope: the dev rules recorded at
# start, by no caller, then team's prices from the steps above, the correction with the
# price it replaced. Only team's are shown here
curl -s -H "Authorization: Bearer $auditor" http://localhost:8080/rules/history | jq -c '.history[] | select(.plan == "team")'
# {"fact":"price","plan":"team","yen":9000,"from":"2026-12-03","tax-treatment":"exclusive","recorded":"2026-12-13","recorded-by":"acme-backend"}
# {"fact":"price","plan":"team","yen":9500,"from":"2027-01-03","tax-treatment":"exclusive","recorded":"2026-12-13","recorded-by":"acme-backend"}
# {"fact":"price","plan":"team","yen":9200,"from":"2026-12-03","tax-treatment":"exclusive","before":{"plan":"team","yen":9000,"from":"2026-12-03","tax-treatment":"exclusive"},"recorded":"2026-12-13","recorded-by":"acme-backend"}
curl -s -w ' (HTTP %{http_code})\n' -H "Authorization: Bearer $reader" http://localhost:8080/rules/history
# {"error":"the caller lacks the scope ledger:audit to read the rules' history"} (HTTP 403)
```

## What is refused

```sh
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
# a cancellation is final for its id: a plan change, or either day of a move, on or after it
# is 409, and so is a cancellation on or before a plan change. One recorded by mistake, or
# one the customer takes back with no gap, is withdrawn by naming its day; a day with none is
# 409. A customer back after a gap is signed up again with POST /customers, under a new id:
# a withdrawal would bill the gap
curl -i -H "Authorization: Bearer $writer" -d "{\"fact\":\"cancellation-withdrawn\",\"from\":\"$today\"}" \
  "http://localhost:8080/customers/$id/facts"
# HTTP/1.1 409 Conflict
# {"error":"Refused {:fact :cancellation-withdrawn, ...}: ... has no cancellation from 2026-12-13 to withdraw"}
curl -i "http://localhost:8080/$owed"
# HTTP/1.1 401 Unauthorized, WWW-Authenticate: Bearer
# {"error":"a Bearer access token is required"}
```

## Another tenant is out of reach

```sh
# acme's client cannot get a token for birch, however it asks, nor a scope it was not given
curl -s -u "acme-backend:$secret" -d grant_type=client_credentials -d audience=kura \
  -d tenant=birch http://localhost:4444/oauth2/token | jq -r .access_token | jq -cR "$claims | {tenant}"
# {"tenant":"acme"}
curl -s -u "acme-backend:$secret" -d grant_type=client_credentials -d audience=kura \
  -d scope=tenant:birch http://localhost:4444/oauth2/token | jq -r .error
# invalid_scope
```

## The token hook

```sh
# the hook answers only Hydra, which sends the key
docker exec kura-hydra wget -q -O- --post-data '{}' http://host.docker.internal:4446/token-hook
# wget: server returned error: HTTP/1.1 401 Unauthorized
```

## Working on birch

The token opens acme only, and a token whose tenant this service does not have is 403.
To work on birch, create a client with the metadata `{"tenant":"birch"}` the same way;
its customer is `cus_01JF3QA5K9D7G2H4B6C8E0S1TZ`, with Basic for 14 days and Pro for 17
in October (`start=2026-10-01&end=2026-11-01&known-on=2026-11-10`, 5,280).

## Hydra and the hook

- A client whose metadata names no tenant gets no token from Hydra (`access_denied`),
  and neither does any client while the hook is not running or Hydra and the hook have
  different keys.
- No secret is in the repository: Hydra draws its own system secret on each start and
  each client's secret when the client is created, and the hook's key is the one you
  drew. Hydra has a compose file of its own, so the transactor's commands in the README
  need no key.
- The hook listens on the address Hydra's container reaches the host by: on Linux the
  `docker0` bridge (172.17.0.1 here), not the local network or loopback; where there is
  no `docker0`, loopback. Docker Desktop forwards `host.docker.internal` to the host's
  loopback, so on a Linux host that has both and runs Hydra on Docker Desktop, run
  `clojure -M:serve` with `KURA_HOOK_HOST=127.0.0.1`; with Docker Engine, as here, leave
  it unset.
- Stop Hydra with `docker compose -f docker/hydra.yaml stop`.

## A new tenant, on a store that lasts

The two dev tenants exist because code records them at start. An operator takes on a
tenant with a command, `clojure -M:tenant <name>`, which creates it in the store the
configuration names, empty, and says so in one line. Both stores above are gone when
their process stops, so the command refuses them. `config/pro-kept.edn` names one that
lasts: the databases under the prefix `kura-kept-` on the dev transactor, kept in its
Docker volume until deleted by hand or until the volume is emptied (README, "Try it").
It has no dev data, so the service starts on it with only the tenants created so far,
and as often as you like. The system property `kura.config` chooses the file. Walked on 2026-12-13, Linux, Docker Engine:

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
  --scope ledger:audit --metadata '{"tenant":"fern"}' --format json | jq -r .client_secret)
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

## Renewal, on a store that lasts

A tenant whose renewal rule says on has its customers' months issued by the service
itself, at start and every hour. The kept store shows it across a restart. Walked on
2026-12-14, Linux, Docker Engine, as the section above but for a tenant `hazel`, whose
client is made as fern's was:

```sh
# with the service running on pro-kept, as above
clojure -J-Dkura.config=pro-kept -M:pro:tenant hazel
# Created tenant hazel
# (hazel-backend registered, token() and rule() defined as for fern)
rule "{\"fact\":\"price\",\"plan\":\"basic\",\"yen\":3100,\"from\":\"$first\",\"tax-treatment\":\"exclusive\"}" > /dev/null
rule "{\"fact\":\"tax-rate\",\"percent\":10,\"from\":\"$first\"}" > /dev/null
rule "{\"fact\":\"renewal\",\"on\":true,\"from\":\"$first\"}"   # renew months from the first of this month
# {"recorded-on":"2026-12-14","rule":{"fact":"renewal","on":true,"from":"2026-12-01"}} (HTTP 200)
rule "{\"fact\":\"renewal\",\"on\":\"yes\",\"from\":\"$first\"}"
# {"error":"Refused {:fact :renewal, :on \"yes\", :from 2026-12-01}: {:on [\"should be a boolean\"]}; a :renewal fact has exactly the keys [:fact :on :from]"} (HTTP 400)
id=$(curl -s -H "Authorization: Bearer $(token "ledger:write ledger:backdate")" \
  -d "{\"plan\":\"basic\",\"from\":\"$first\"}" http://localhost:8080/customers | jq -r '."customer-id"')
```

Stop the service and start it again on the same file. At start it renews, and prints a
line for each tenant it issued for:

```
Serving on port 8080 - Ctrl-C to stop
renewal 2026-12-14 tenant=hazel issued=1
```

```sh
next=$(date -u -d "$first +1 month" +%F)
curl -s -H "Authorization: Bearer $(token ledger:audit)" "http://localhost:8080/customers/$id/history" | jq -c '.history[]'
# {"fact":"sign-up","plan":"basic","from":"2026-12-01","recorded":"2026-12-14","recorded-by":"hazel-backend"}
# {"fact":"issued","start":"2026-12-01","subtotal":3100,"tax":310,"total":3410,"credit-applied":0,"settled-as":"charge","recorded":"2026-12-14","recorded-by":"renewal"}
curl -s -H "Authorization: Bearer $(token ledger:issue)" -d "{\"start\":\"$first\",\"end\":\"$next\"}" \
  -w ' (HTTP %{http_code})\n' "http://localhost:8080/customers/$id/issued"   # by hand: already settled
# {"error":"Nothing to issue: cus_...'s period from 2026-12-01 is settled as known on 2026-12-14"} (HTTP 409)
```

The next month is issued on the day it begins, by the first run that day. Until the
rule is turned off, every start and every hour renews hazel; delete its `kura-kept-`
database to be rid of it.

## Collection

The same run collects what was issued as a charge while renewal was on, through the
payment port, a simulated gateway that pays everything and moves no money. Walked on
2026-12-14, on the kept store above, after the change that added collection: hazel's
December, issued before it, was collected at the next start (Hydra restarted too, so
hazel's client was registered again, as above).

```
Serving on port 8080 - Ctrl-C to stop
renewal 2026-12-14 tenant=hazel issued=0 collected=1 unanswered=0
```

```sh
curl -s -H "Authorization: Bearer $(token ledger:audit)" "http://localhost:8080/customers/$id/history" | jq -c '.history[]'
# {"fact":"sign-up","plan":"basic","from":"2026-12-01","recorded":"2026-12-14","recorded-by":"hazel-backend"}
# {"fact":"issued","start":"2026-12-01","subtotal":3100,"tax":310,"total":3410,"credit-applied":0,"settled-as":"charge","recorded":"2026-12-14","recorded-by":"renewal"}
# {"fact":"collection","start":"2026-12-01","amount":3410,"key":"kura_...","recorded":"2026-12-14","recorded-by":"renewal"}
# {"fact":"collected","start":"2026-12-01","key":"kura_...","outcome":"paid","reference":"sim_1","recorded":"2026-12-14","recorded-by":"renewal"}
```

The attempt is on record before the gateway is asked, under a random key, and the answer
after. Starting again collects nothing more: the amount is answered.

## Retries

How hard Kura tries again after a decline is hazel's rule. The dev gateway pays
everything, so a decline, its retries and the cancellation after the last one are seen in
the tests (`kura.renewal-test`); here, the rule. Walked on 2026-12-14, as above:

```sh
rule "{"fact":"retries","days":[1,3,7],"from":"$first"}"   # 1, 3 and 7 days after a first decline
# {"recorded-on":"2026-12-14","rule":{"fact":"retries","days":[1,3,7],"from":"2026-12-01"}} (HTTP 200)
rule "{"fact":"retries","days":[7,3],"from":"$first"}"
# {"error":"Refused {:fact :retries, :days [7 3], :from 2026-12-01}: {:days [\"should rise, each day later than the one before\"]}; a :retries fact has exactly the keys [:fact :days :from]"} (HTTP 400)
curl -s -H "Authorization: Bearer $(token ledger:audit)" http://localhost:8080/rules/history | jq -c '.history[] | select(.fact == "retries")'
# {"fact":"retries","days":[1,3,7],"from":"2026-12-01","recorded":"2026-12-14","recorded-by":"hazel-backend"}
```

With this rule, a payment declined on a day is tried again one, three and seven days
later; if the last is declined too, the customer is cancelled from the end of its last
issued period, for `payment-failed`, and its history shows the attempts and the
cancellation, recorded by `renewal`.

## The operator's page

A tenant's operator reads a customer's account in a browser: where it stands, a row a
month of what was issued and collected, one month's invoice with its reasons, and its
history. On the dev service of "Start the issuer and the service" (`config/local.edn`, the
dev data), with the page built before `clojure -M:serve`:

```sh
clojure -M:cljs:operator   # target/operator/kura/operator.js, on the :serve path
# acme's operator: a public client (no secret) that signs in with an authorization code and
# PKCE, back to the page, and may only read
docker exec kura-hydra hydra create client --endpoint http://127.0.0.1:4445 --id acme-operator \
  --grant-type authorization_code --response-type code --audience kura \
  --scope ledger:read --scope ledger:audit --redirect-uri http://localhost:8080/operator \
  --token-endpoint-auth-method none --metadata '{"tenant":"acme"}'
```

Open http://localhost:8080/operator#/cus_01JF3Q8Z7M2N4P6R8T0V2W4X6Y/2026-09-01, the dev
customer's September, and sign in as tenant `acme`. Hydra sends the browser to the dev
login app (`kura.dev-login`, port 4447), which accepts at once, and back to the page with a
code, which the page trades for a token; the page then opens the month the link named.
Walked on 2026-12-15 in headless Chrome, over the DevTools protocol, each month of the
statement in turn:

```
Oct 1 – Nov 1, 2026 | ¥3,410 | ¥2,626 | —  =>  due ¥0 · ✓ Checked in this browser: the same total
Sep 1 – Oct 1, 2026 | ¥4,535 2 issues, last kept as credit |  | —  =>  due ¥0 · ✓ Checked in this browser: the same total
Aug 1 – Sep 1, 2026 | ¥6,820 |  | —  =>  due ¥0 · ✓ Checked in this browser: the same total
Jul 1 – Aug 1, 2026 | ¥5,720 2 issues |  | —  =>  due ¥0 · ✓ Checked in this browser: the same total
```

The customer was cancelled from 14 October, so the statement ends with October. July and
September are prorated: the page worked them out again from the reasons the server gave,
with the server's own `kura.core.owed`, and the totals agree. The payment column is empty:
acme has no renewal rule, so nothing was collected. A reload keeps the customer and the
month; the request log shows only GETs from the page. Its token cannot write: the client
was registered with reading scopes only, and the API answers 403 to every write it is sent
with (`the-operators-token-reads-and-cannot-write` in `kura.adapter.http-test`).
