#!/bin/bash
# 試験用の使い捨てDBを始める、止める。使い方: dev/testdb.sh start|stop
set -eu
D=${DBMCP_TESTDB:-/tmp/dbmcp-testdb}
PG=/usr/lib/postgresql/16/bin
case "$1" in
start)
  mkdir -p "$D"; chmod 755 "$D"
  if [ ! -d "$D/pg" ]; then
    install -d -o postgres "$D/pg"
    su postgres -s /bin/bash -c "$PG/initdb -D $D/pg -U admin --auth=trust -E UTF8 --locale=C.UTF-8" >/dev/null
    echo "host all all 127.0.0.1/32 scram-sha-256" > "$D/pg/pg_hba.conf"
    echo "local all all trust" >> "$D/pg/pg_hba.conf"
  fi
  su postgres -s /bin/bash -c "$PG/pg_ctl -D $D/pg -o '-p 55432 -c listen_addresses=127.0.0.1 -k $D/pg' -l $D/pg/log -w start" >/dev/null
  $PG/psql -h "$D/pg" -p 55432 -U admin postgres -v ON_ERROR_STOP=1 -q -f "$(dirname "$0")/testdb-pg.sql" 2>&1 | grep -v NOTICE || true
  if [ ! -d "$D/my" ]; then
    install -d -o mysql "$D/my"
    mysqld --no-defaults --initialize-insecure --user=mysql --datadir="$D/my" 2>"$D/my.log"
  fi
  install -d -o mysql "$D/myrun"
  (setsid mysqld --no-defaults --user=mysql --datadir="$D/my" --port=53306 --bind-address=127.0.0.1 --socket="$D/myrun/s" \
     --mysqlx=0 --pid-file="$D/myrun/pid" --default-time-zone=+00:00 >>"$D/my.log" 2>&1 </dev/null &)
  for i in $(seq 60); do mysqladmin --no-defaults -uroot -S "$D/myrun/s" ping >/dev/null 2>&1 && break; sleep 0.5; done
  mysql --no-defaults --default-character-set=utf8mb4 -uroot -S "$D/myrun/s" < "$(dirname "$0")/testdb-mysql.sql"
  echo "started: PostgreSQL 55432, MySQL 53306";;
stop)
  su postgres -s /bin/bash -c "$PG/pg_ctl -D $D/pg -m fast stop" >/dev/null || true
  mysqladmin --no-defaults -uroot -S "$D/myrun/s" shutdown || true
  rm -rf "$D";;
esac
