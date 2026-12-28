#!/bin/bash
set -e

GREEN='\033[0;32m'
RED='\033[0;31m'
YELLOW='\033[1;33m'
NC='\033[0m'

# Переходим в папку сервера
cd "$(dirname "$0")"

echo -e "${GREEN}╔══════════════════════════════════════════╗${NC}"
echo -e "${GREEN}║   🚀 Proles Deploy — Backend Only         ║${NC}"
echo -e "${GREEN}╚══════════════════════════════════════════╝${NC}"
echo ""

# Проверяем что dist существует
if [ ! -d "dist" ]; then
    echo -e "${RED}❌ Папка dist/ не найдена!${NC}"
    echo -e "${YELLOW}   Сначала запустите: /root/build-frontend.sh${NC}"
    exit 1
fi

DIST_SIZE=$(du -sh dist | cut -f1)
echo -e "${GREEN}   📦 Frontend dist: $DIST_SIZE${NC}"
echo ""

echo -e "${GREEN}[1/3] Сборка Docker-образа...${NC}"
docker compose build server

echo -e "${GREEN}[2/3] Проверка во временном контейнере...${NC}"
docker rm -f server-verify >/dev/null 2>&1 || true

cleanup_verify() {
    docker rm -f server-verify >/dev/null 2>&1 || true
}
trap cleanup_verify EXIT

# Проверочный экземпляр использует ту же БД для проверки подключения и миграций,
# но не запускает Telegram polling и фоновые операции с суточными.
docker compose run -d --no-deps \
    --name server-verify \
    --publish 127.0.0.1:18081:8080 \
    --env PROLES_VERIFY_MODE=true \
    server >/dev/null

VERIFY_TIMEOUT_SECONDS="${VERIFY_TIMEOUT_SECONDS:-240}"

wait_for_healthy() {
    local container="$1"
    local timeout_seconds="$2"
    local elapsed=0
    local health_status
    local running

    while [ "$elapsed" -le "$timeout_seconds" ]; do
        health_status=$(docker inspect -f '{{.State.Health.Status}}' "$container" 2>/dev/null || echo "missing")
        running=$(docker inspect -f '{{.State.Running}}' "$container" 2>/dev/null || echo "false")

        if [ "$health_status" = "healthy" ]; then
            echo -e "${GREEN}   ✅ Контейнер $container прошёл healthcheck${NC}"
            return 0
        fi

        if [ "$running" != "true" ] || [ "$health_status" = "unhealthy" ]; then
            echo -e "${RED}❌ Контейнер $container остановился или стал unhealthy (status: $health_status)${NC}"
            docker logs --tail 80 "$container" 2>/dev/null || true
            return 1
        fi

        echo -e "${YELLOW}   ⏳ $container: $health_status ($elapsed/$timeout_seconds сек.)${NC}"
        sleep 5
        elapsed=$((elapsed + 5))
    done

    echo -e "${RED}❌ Истекло время ожидания healthcheck для $container${NC}"
    docker logs --tail 80 "$container" 2>/dev/null || true
    return 1
}

if ! wait_for_healthy server-verify "$VERIFY_TIMEOUT_SECONDS"; then
    echo -e "${GREEN}✅ Рабочий сервер не затронут и продолжает работать${NC}"
    exit 1
fi

docker rm -f server-verify >/dev/null 2>&1 || true
trap - EXIT

echo -e "${GREEN}[3/3] Переключение на проверенный образ...${NC}"
if ! docker compose up -d --no-deps --force-recreate server; then
    echo -e "${RED}❌ Не удалось запустить новый контейнер${NC}"
    docker compose logs --tail 100 server 2>/dev/null || true
    exit 1
fi

SERVER_CONTAINER_ID=$(docker compose ps -a -q server)
if [ -z "$SERVER_CONTAINER_ID" ]; then
    echo -e "${RED}❌ Не удалось получить ID нового сервера${NC}"
    docker compose ps -a server 2>/dev/null || true
    exit 1
fi

if ! wait_for_healthy "$SERVER_CONTAINER_ID" "$VERIFY_TIMEOUT_SECONDS"; then
    echo -e "${RED}❌ Новый сервер запущен, но не прошёл healthcheck. Проверьте логи контейнера.${NC}"
    exit 1
fi


echo ""
echo -e "${GREEN}╔══════════════════════════════════════════╗${NC}"
echo -e "${GREEN}║   🎉 Deploy успешен!                       ║${NC}"
echo -e "${GREEN}║   🌐 http://$(hostname -I | awk '{print $1}'):8080       ║${NC}"
echo -e "${GREEN}╚══════════════════════════════════════════╝${NC}"