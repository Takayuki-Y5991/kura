-- bin/sql/postgres-user.sql, postgres-db.sql and postgres-table.sql of Datomic Pro 1.0.7745 in
-- one file, run by the postgres image of sql.yaml on an empty volume. Changed: the role's password,
-- a dev-only one, not a secret; WITH (OIDS=FALSE), the default since PostgreSQL 12, left out.
CREATE ROLE datomic LOGIN PASSWORD 'kura-dev-sql';

CREATE DATABASE datomic
 WITH OWNER = postgres
      TEMPLATE template0
      ENCODING = 'UTF8'
      TABLESPACE = pg_default
      LC_COLLATE = 'en_US.UTF-8'
      LC_CTYPE = 'en_US.UTF-8'
      CONNECTION LIMIT = -1;

\connect datomic

CREATE TABLE datomic_kvs
(
 id text NOT NULL,
 rev integer,
 map text,
 val bytea,
 CONSTRAINT pk_id PRIMARY KEY (id )
);
ALTER TABLE datomic_kvs
 OWNER TO postgres;
GRANT ALL ON TABLE datomic_kvs TO postgres;
GRANT ALL ON TABLE datomic_kvs TO public;
