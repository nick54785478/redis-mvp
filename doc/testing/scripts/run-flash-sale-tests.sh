#!/usr/bin/env bash
set -euo pipefail

# ==============================================================================
# Flash Sale API 測試腳本 (Bash / curl 版本，涵蓋 TC-01 ~ TC-07)
# 使用方式：
#   ./doc/testing/scripts/run-flash-sale-tests.sh
# 環境變數覆寫：
#   BASE_URL=http://localhost:8080 REDIS_HOST=localhost REDIS_PORT=6379 \
#   REDIS_PASSWORD=0935 SKIP_REDIS_INIT=false ./doc/testing/scripts/run-flash-sale-tests.sh
# ==============================================================================

BASE_URL="${BASE_URL:-http://localhost:8080}"
REDIS_HOST="${REDIS_HOST:-localhost}"
REDIS_PORT="${REDIS_PORT:-6379}"
REDIS_PASSWORD="${REDIS_PASSWORD:-0935}"
SKIP_REDIS_INIT="${SKIP_REDIS_INIT:-false}"

ENDPOINT="${BASE_URL%/}/api/v1/flash-sales/purchase"
RUN_ID="$(date +%Y%m%d%H%M%S)"

PASSED=0
FAILED=0

redis_cmd() {
  if [[ "$SKIP_REDIS_INIT" == "true" ]]; then
    return 0
  fi
  if [[ -n "$REDIS_PASSWORD" ]]; then
    redis-cli -h "$REDIS_HOST" -p "$REDIS_PORT" -a "$REDIS_PASSWORD" --no-auth-warning "$@" >/dev/null
  else
    redis-cli -h "$REDIS_HOST" -p "$REDIS_PORT" "$@" >/dev/null
  fi
}

call_api() {
  local payload="$1"
  curl -sS -w "\n%{http_code}" \
    -X POST "$ENDPOINT" \
    -H "Content-Type: application/json" \
    -d "$payload"
}

assert_result() {
  local name="$1"
  local ok="$2"
  local detail="$3"
  if [[ "$ok" == "true" ]]; then
    PASSED=$((PASSED + 1))
    echo "[PASS] $name"
  else
    FAILED=$((FAILED + 1))
    echo "[FAIL] $name"
  fi
  echo "       $detail"
}

echo "============================================================"
echo " Flash Sale API 測試開始 ($ENDPOINT)"
echo "============================================================"

if [[ "$SKIP_REDIS_INIT" != "true" ]]; then
  PROD_BASIC="PROD-APPLE-WATCH-${RUN_ID}"
  PROD_SOLDOUT="PROD-SOLD-OUT-${RUN_ID}"
  PROD_SINGLE="PROD-CONCUR-SINGLE-${RUN_ID}"
  PROD_MULTI="PROD-CONCUR-MULTI-${RUN_ID}"
  redis_cmd SET "inventory:${PROD_BASIC}" 10
  redis_cmd SET "inventory:${PROD_SOLDOUT}" 0
  redis_cmd SET "inventory:${PROD_SINGLE}" 100
  redis_cmd SET "inventory:${PROD_MULTI}" 10
else
  PROD_BASIC="PROD-APPLE-WATCH"
  PROD_SOLDOUT="PROD-SOLD-OUT"
  PROD_SINGLE="PROD-CONCUR-SINGLE"
  PROD_MULTI="PROD-CONCUR-MULTI"
fi

# TC-01: 正常搶購成功
USER1="USER-001-${RUN_ID}"
RESP="$(call_api "{\"userId\":\"${USER1}\",\"productId\":\"${PROD_BASIC}\"}")"
CODE="$(echo "$RESP" | tail -n1)"
BODY="$(echo "$RESP" | sed '$d')"
if [[ "$CODE" == "200" && "$BODY" == *"搶購成功"* ]]; then
  assert_result "TC-01 首次搶購成功" "true" "Status=$CODE, Body=$BODY"
else
  assert_result "TC-01 首次搶購成功" "false" "Status=$CODE, Body=$BODY"
fi

# TC-02: 重複購買攔截 (等待限流視窗過後)
sleep 1.2
RESP="$(call_api "{\"userId\":\"${USER1}\",\"productId\":\"${PROD_BASIC}\"}")"
CODE="$(echo "$RESP" | tail -n1)"
BODY="$(echo "$RESP" | sed '$d')"
if [[ "$CODE" == "200" && "$BODY" == *"無法重複購買"* ]]; then
  assert_result "TC-02 重複購買攔截" "true" "Status=$CODE, Body=$BODY"
else
  assert_result "TC-02 重複購買攔截" "false" "Status=$CODE, Body=$BODY"
fi

# TC-03: 1 秒內連點觸發 429 限流
USER_RATE="USER-RATE-${RUN_ID}"
PAYLOAD_RATE="{\"userId\":\"${USER_RATE}\",\"productId\":\"${PROD_BASIC}\"}"
RESP1="$(call_api "$PAYLOAD_RATE")"
CODE1="$(echo "$RESP1" | tail -n1)"
BODY1="$(echo "$RESP1" | sed '$d')"
RESP2="$(call_api "$PAYLOAD_RATE")"
CODE2="$(echo "$RESP2" | tail -n1)"
BODY2="$(echo "$RESP2" | sed '$d')"
if [[ "$CODE1" == "200" && "$BODY1" == *"搶購成功"* && "$CODE2" == "429" ]]; then
  assert_result "TC-03 短時間連點觸發 429 限流" "true" "1st=$CODE1, 2nd=$CODE2 ($BODY2)"
else
  assert_result "TC-03 短時間連點觸發 429 限流" "false" "1st=$CODE1 ($BODY1), 2nd=$CODE2 ($BODY2)"
fi

# TC-04: 商品已售完
RESP="$(call_api "{\"userId\":\"USER-SOLDOUT-${RUN_ID}\",\"productId\":\"${PROD_SOLDOUT}\"}")"
CODE="$(echo "$RESP" | tail -n1)"
BODY="$(echo "$RESP" | sed '$d')"
if [[ "$CODE" == "200" && "$BODY" == *"已售完"* ]]; then
  assert_result "TC-04 商品已售完" "true" "Status=$CODE, Body=$BODY"
else
  assert_result "TC-04 商品已售完" "false" "Status=$CODE, Body=$BODY"
fi

# TC-05: 參數驗證失敗 (HTTP 400)
RESP="$(call_api "{\"userId\":\"\",\"productId\":\"${PROD_BASIC}\"}")"
CODE="$(echo "$RESP" | tail -n1)"
BODY="$(echo "$RESP" | sed '$d')"
if [[ "$CODE" == "400" && "$BODY" == *"使用者 ID 不能為空"* ]]; then
  assert_result "TC-05a userId 空白回傳 400" "true" "Status=$CODE, Body=$BODY"
else
  assert_result "TC-05a userId 空白回傳 400" "false" "Status=$CODE, Body=$BODY"
fi

RESP="$(call_api "{\"userId\":\"USER-VAL\",\"productId\":\"   \"}")"
CODE="$(echo "$RESP" | tail -n1)"
BODY="$(echo "$RESP" | sed '$d')"
if [[ "$CODE" == "400" && "$BODY" == *"商品 ID 不能為空"* ]]; then
  assert_result "TC-05b productId 空白回傳 400" "true" "Status=$CODE, Body=$BODY"
else
  assert_result "TC-05b productId 空白回傳 400" "false" "Status=$CODE, Body=$BODY"
fi

# TC-06: 單一使用者 50 併發連點壓測
TMP_SINGLE="$(mktemp)"
for _ in $(seq 1 50); do
  (
    curl -sS -w "|%{http_code}\n" -X POST "$ENDPOINT" \
      -H "Content-Type: application/json" \
      -d "{\"userId\":\"USER-HACKER-${RUN_ID}\",\"productId\":\"${PROD_SINGLE}\"}" >> "$TMP_SINGLE"
  ) &
done
wait
SINGLE_SUCCESS="$(grep -c "搶購成功" "$TMP_SINGLE" || true)"
SINGLE_429="$(grep -c "|429" "$TMP_SINGLE" || true)"
rm -f "$TMP_SINGLE"
if [[ "$SINGLE_SUCCESS" -eq 1 ]]; then
  assert_result "TC-06 單一使用者 50 併發僅 1 次成功" "true" "Success=$SINGLE_SUCCESS, RateLimited(429)=$SINGLE_429"
else
  assert_result "TC-06 單一使用者 50 併發僅 1 次成功" "false" "Success=$SINGLE_SUCCESS, RateLimited(429)=$SINGLE_429"
fi

# TC-07: 100 人併發搶 10 件庫存 (防超賣)
TMP_MULTI="$(mktemp)"
for i in $(seq 0 99); do
  (
    curl -sS -w "|%{http_code}\n" -X POST "$ENDPOINT" \
      -H "Content-Type: application/json" \
      -d "{\"userId\":\"USER-NORMAL-${RUN_ID}-${i}\",\"productId\":\"${PROD_MULTI}\"}" >> "$TMP_MULTI"
  ) &
done
wait
MULTI_SUCCESS="$(grep -c "搶購成功" "$TMP_MULTI" || true)"
MULTI_SOLDOUT="$(grep -c "已售完" "$TMP_MULTI" || true)"
rm -f "$TMP_MULTI"
if [[ "$MULTI_SUCCESS" -eq 10 && "$MULTI_SOLDOUT" -eq 90 ]]; then
  assert_result "TC-07 100 人併發搶 10 件精準防超賣" "true" "Success=$MULTI_SUCCESS, SoldOut=$MULTI_SOLDOUT"
else
  assert_result "TC-07 100 人併發搶 10 件精準防超賣" "false" "Success=$MULTI_SUCCESS, SoldOut=$MULTI_SOLDOUT"
fi

echo "============================================================"
echo " 測試總結：通過 ${PASSED} / 失敗 ${FAILED}"
echo " MySQL (redis_flash_sale.flash_sale_orders): 商品 ID ${PROD_MULTI} 預期落庫 10 筆"
echo "============================================================"

if [[ "$FAILED" -gt 0 ]]; then
  exit 1
fi
