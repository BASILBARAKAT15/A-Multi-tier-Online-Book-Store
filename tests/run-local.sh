#!/bin/bash
# Starts the whole Lab 2 system WITHOUT docker: 2 catalog replicas,
# 2 order replicas and the front-end, each as its own Java process.
#
#   mvn clean package -DskipTests        # builds target/catalog-service-1.0-SNAPSHOT.jar
#   bash tests/run-local.sh start        # start (logs in logs/*.log)
#   bash tests/run-local.sh stop         # stop everything
#
# Every replica gets its own data directory under RUN_DIR (default
# ./local-data), so the replicas really have separate database files.

JAR=${JAR:-target/catalog-service-1.0-SNAPSHOT.jar}
RUN_DIR=${RUN_DIR:-local-data}
LOG_DIR=${LOG_DIR:-logs}
CACHE_ENABLED=${CACHE_ENABLED:-true}

start_one() { # name class env...
    local name=$1 class=$2
    shift 2
    env "$@" java -cp "$JAR" "org.example.$class" > "$LOG_DIR/$name.log" 2>&1 &
    echo $! > "$LOG_DIR/$name.pid"
    echo "started $name (pid $!)"
}

case "$1" in
start)
    mkdir -p "$LOG_DIR"
    rm -rf "$RUN_DIR"
    for d in catalog1 catalog2 order1 order2; do mkdir -p "$RUN_DIR/$d"; done
    # Both catalog replicas start from the same seed file.
    cp data/catalog1/books.json "$RUN_DIR/catalog1/books.json"
    cp data/catalog1/books.json "$RUN_DIR/catalog2/books.json"

    start_one catalog1 CatalogService PORT=4567 DATA_DIR=$RUN_DIR/catalog1 \
        PEER_URLS=http://localhost:4570 FRONTEND_URL=http://localhost:4568
    start_one catalog2 CatalogService PORT=4570 DATA_DIR=$RUN_DIR/catalog2 \
        PRIMARY_URL=http://localhost:4567 FRONTEND_URL=http://localhost:4568
    start_one order1 OrderService PORT=4569 DATA_DIR=$RUN_DIR/order1 \
        CATALOG_URL=http://localhost:4567,http://localhost:4570 \
        PEER_URLS=http://localhost:4571
    start_one order2 OrderService PORT=4571 DATA_DIR=$RUN_DIR/order2 \
        CATALOG_URL=http://localhost:4567,http://localhost:4570 \
        PEER_URLS=http://localhost:4569
    start_one frontend FrontendService PORT=4568 \
        CATALOG_URL=http://localhost:4567,http://localhost:4570 \
        ORDER_URL=http://localhost:4569,http://localhost:4571 \
        CACHE_ENABLED=$CACHE_ENABLED
    sleep 4
    echo "front-end: http://localhost:4568"
    ;;
stop)
    for f in "$LOG_DIR"/*.pid; do
        [ -f "$f" ] && kill "$(cat "$f")" 2>/dev/null && echo "stopped $(basename "$f" .pid)"
        rm -f "$f"
    done
    ;;
*)
    echo "usage: bash tests/run-local.sh start|stop"
    ;;
esac
