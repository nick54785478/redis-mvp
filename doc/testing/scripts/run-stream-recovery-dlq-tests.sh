#!/usr/bin/env bash
set -euo pipefail

# ==============================================================================
# Redis Stream 三層重試、PEL 補償與死信佇列（DLQ）測試腳本 (Bash 版本)
# 使用方式：
#   ./doc/testing/scripts/run-stream-recovery-dlq-tests.sh [unit|integration|live|all]
# ==============================================================================

MODE="${1:-unit}"
REDIS_HOST="${REDIS_HOST:-localhost}"
REDIS_PORT="${REDIS_PORT:-6379}"
REDIS_PASSWORD="${REDIS_PASSWORD:-0935}"
STREAM_KEY="${STREAM_KEY:-stream:outbound:orders}"
DLQ_KEY="${DLQ_KEY:-stream:dlq:orders}"
GROUP_NAME="${GROUP_NAME:-order-service-group}"
WAIT_TIMEOUT="${WAIT_TIMEOUT:-90}"

redis_cmd() {
  if [[ -n "$REDIS_PASSWORD" ]]; then
    redis-cli -h "$REDIS_HOST" -p "$REDIS_PORT" -a "$REDIS_PASSWORD" --no-auth-warning "$@"
  else
    redis-cli -h "$REDIS_HOST" -p "$REDIS_PORT" "$@"
  fi
}

run_unit() {
  echo "=== [unit] FlashSaleOrderConsumerRecoveryUnitTest ==="
  ./mvnw test -Dtest=FlashSaleOrderConsumerRecoveryUnitTest
}

run_integration() {
  echo "=== [integration] FlashSaleOrderConsumerRecoveryIntegrationTest ==="
  ./mvnw test -Dtest=FlashSaleOrderConsumerRecoveryIntegrationTest
}

run_live() {
  echo "=== [live] 活體注入毒藥訊息並驗證 DLQ 與 PEL 歸零 ==="
  local tag marker dlq_before dlq_after pel elapsed
  tag="$(date +%Y%m%d%H%M%S)"
  marker="POISON-SH-${tag}"
  dlq_before="$(redis_cmd XLEN "$DLQ_KEY")"

  echo "注入毒藥訊息 (marker=${marker}) 至 ${STREAM_KEY}..."
  redis_cmd XADD "$STREAM_KEY" "*" corruptedField "$marker" >/dev/null

  elapsed=0
  while (( elapsed < WAIT_TIMEOUT )); do
    sleep 2
    elapsed=$((elapsed + 2))
    dlq_after="$(redis_cmd XLEN "$DLQ_KEY")"
    pel="$(redis_cmd XPENDING "$STREAM_KEY" "$GROUP_NAME" | head -n1)"
    echo "  監控中 (${elapsed}s)... PEL=${pel}, DLQ=${dlq_after} (原=${dlq_before})"
    if [[ "$dlq_after" -gt "$dlq_before" && "$pel" == "0" ]]; then
      echo "[PASS] 毒藥訊息已自動轉入 ${DLQ_KEY} 且原群組 PEL 歸零！"
      redis_cmd XREVRANGE "$DLQ_KEY" + - COUNT 1
      return 0
    fi
  done

  echo "[FAIL] 等待逾時 (${WAIT_TIMEOUT}s)，請確認應用已啟動且 claim-min-idle-time / max-retries 設定。"
  return 1
}

case "$MODE" in
  unit)        run_unit ;;
  integration) run_integration ;;
  live)        run_live ;;
  all)         run_unit; run_integration ;;
  *)
    echo "未知模式: $MODE (請使用 unit | integration | live | all)"
    exit 1
    ;;
esac
