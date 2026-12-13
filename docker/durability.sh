#!/usr/bin/env bash
# Restart and backup/restore on the dev transactor, or on PostgreSQL storage, run from anywhere in kura/:
#   docker/durability.sh        or, on PostgreSQL storage (docker/sql.yaml):   docker/durability.sh sql
# Starts the transactor first with `up -d --build`, so a changed Dockerfile or compose file is
# applied (`compose restart` alone would keep the old container).
# Records the demo's story in a new database, then checks the same answers (1) after
# `docker compose restart` and (2) after backup-db, emptying the storage volume, and restore-db
# into a new database name. Step 2 deletes every database on the transactor (volume kura_kura-datomic-data,
# or with sql the PostgreSQL volume kura-sql_kura-postgres-data).
set -euo pipefail
cd "$(dirname "$0")/.."
if [ "${1:-}" = sql ]; then
  compose=(docker compose -f docker/sql.yaml); transactor=kura-transactor-sql
  volume=kura-sql_kura-postgres-data; config=pro-sql
  # after "System started" it refused new peers for about 10 s more (measured on 2026-12-13)
  settle=12
  # the dev-only password of docker/postgres-datomic.sql; PostgreSQL as the transactor's container reaches it
  uri() { echo "datomic:sql://$1?jdbc:postgresql://postgres:5432/datomic?user=datomic&password=kura-dev-sql"; }
else
  compose=(docker compose -f docker/compose.yaml); transactor=kura-transactor
  volume=kura_kura-datomic-data; config=pro; settle=0
  uri() { echo "datomic:dev://localhost:4334/$1?password=kura-dev"; }
fi
# a tenant's database is its store's prefix and its name; the scripts use the tenant "default"
name="kura-durability-$(date +%s)"
restored="$name-restored"
out=$(mktemp -d)
run() { clojure -J-Dkura.config=$config -M:pro:dev docker/durability.clj "$@"; }
wait_started() { # the transactor logs "System started" once it takes connections, after each start
  local since; since=$(docker inspect -f '{{.State.StartedAt}}' $transactor)
  for _ in $(seq 60); do docker logs --since "$since" $transactor 2>&1 | grep -q "System started" && { sleep $settle; return; }; sleep 2; done
  echo "transactor did not start" >&2; exit 1
}

"${compose[@]}" up -d --build
wait_started
run record "$name-" "$out/answers.edn"

echo "== restart"
"${compose[@]}" restart
wait_started
run check "$name-" "$out/answers.edn"

echo "== backup, empty the storage, restore"
docker exec $transactor bin/datomic backup-db "$(uri "$name-default")" "file:/backup/$name"
"${compose[@]}" down
docker volume rm $volume
"${compose[@]}" up -d
wait_started
docker exec $transactor bin/datomic restore-db "file:/backup/$name" "$(uri "$restored-default")"
run check "$restored-" "$out/answers.edn"
