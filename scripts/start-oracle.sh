#!/usr/bin/env bash
set -euo pipefail

CONTAINER_NAME="oracle-concurrency-demo"
IMAGE="gvenzl/oracle-free:slim"
ORACLE_PASSWORD="${ORACLE_PASSWORD:-pass123}"

wait_until_ready() {
  echo "Oracle コンテナ (${CONTAINER_NAME}) の起動を待機しています..."
  while true; do
    if docker logs "${CONTAINER_NAME}" 2>&1 | grep -q "DATABASE IS READY TO USE!"; then
      echo "Oracle の準備が完了しました (localhost:1521/FREEPDB1, user=demo)"
      return 0
    fi
    if [ "$(docker inspect -f '{{.State.Running}}' "${CONTAINER_NAME}" 2>/dev/null || echo false)" != "true" ]; then
      echo "エラー: コンテナ ${CONTAINER_NAME} が異常終了しました。" >&2
      docker logs --tail 50 "${CONTAINER_NAME}" >&2 || true
      return 1
    fi
    sleep 2
  done
}

if docker ps --format '{{.Names}}' | grep -qx "${CONTAINER_NAME}"; then
  echo "既存のコンテナ ${CONTAINER_NAME} は既に起動中です。"
  wait_until_ready
  exit 0
fi

if docker ps -a --format '{{.Names}}' | grep -qx "${CONTAINER_NAME}"; then
  echo "停止中のコンテナ ${CONTAINER_NAME} を削除して再作成します..."
  docker rm "${CONTAINER_NAME}" >/dev/null
fi

echo "Oracle コンテナを起動します (${IMAGE})..."
docker run -d \
  --name "${CONTAINER_NAME}" \
  -p 1521:1521 \
  -e ORACLE_PASSWORD="${ORACLE_PASSWORD}" \
  -e APP_USER=demo \
  -e APP_USER_PASSWORD="${ORACLE_PASSWORD}" \
  "${IMAGE}" >/dev/null

wait_until_ready
