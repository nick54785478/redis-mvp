#!/usr/bin/env bash
set -euo pipefail

# ==============================================================================
# Product 動靜分離與旁路緩存 API 測試腳本 (Bash / curl 版本，涵蓋 PTC-01 ~ PTC-09)
# 使用方式：
#   ./doc/testing/scripts/run-product-cache-aside-tests.sh
# ==============================================================================

BASE_URL="${BASE_URL:-http://localhost:8080}"
REDIS_HOST="${REDIS_HOST:-localhost}"
REDIS_PORT="${REDIS_PORT:-6379}"
REDIS_PASSWORD="${REDIS_PASSWORD:-0935}"
SKIP_REDIS_CHECKS="${SKIP_REDIS_CHECKS:-false}"

PRODUCTS_URL="${BASE_URL%/}/api/v1/products"
FLASHSALE_URL="${BASE_URL%/}/api/v1/flash-sales/purchase"
RUN_ID="$(date +%Y%m%d%H%M%S)"

PASSED=0
FAILED=0

redis_cmd() {
  if [[ "$SKIP_REDIS_CHECKS" == "true" ]]; then
    return 0
  fi
  if [[ -n "$REDIS_PASSWORD" ]]; then
    redis-cli -h "$REDIS_HOST" -p "$REDIS_PORT" -a "$REDIS_PASSWORD" --no-auth-warning "$@"
  else
    redis-cli -h "$REDIS_HOST" -p "$REDIS_PORT" "$@"
  fi
}

call_api() {
  local method="$1"
  local url="$2"
  local payload="${3:-}"
  if [[ -n "$payload" ]]; then
    curl -sS -w "\n%{http_code}" -X "$method" "$url" \
      -H "Content-Type: application/json" -d "$payload"
  else
    curl -sS -w "\n%{http_code}" -X "$method" "$url"
  fi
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

PROD_MAIN="PROD-API-${RUN_ID}-001"
PROD_MISSING="PROD-API-${RUN_ID}-MISSING"
PROD_FLASH="PROD-API-${RUN_ID}-FLASH"
PROD_UPD="PROD-API-${RUN_ID}-UPD"

echo "============================================================"
echo " Product 動靜分離與旁路緩存 API 測試開始 ($PRODUCTS_URL)"
echo "============================================================"

# PTC-01: 建立商品與重複衝突
CREATE_JSON="{\"productId\":\"${PROD_MAIN}\",\"name\":\"Apple Watch Ultra 2\",\"description\":\"鈦金屬限量秒殺版\",\"price\":27900.00,\"initialStock\":50}"
RESP="$(call_api POST "$PRODUCTS_URL" "$CREATE_JSON")"
CODE="$(echo "$RESP" | tail -n1)"
BODY="$(echo "$RESP" | sed '$d')"
if [[ "$CODE" == "201" && "$BODY" == *"\"availableStock\":50"* ]]; then
  assert_result "PTC-01a 建立商品並自動預熱庫存 50" "true" "Status=$CODE"
else
  assert_result "PTC-01a 建立商品並自動預熱庫存 50" "false" "Status=$CODE, Body=$BODY"
fi

RESP="$(call_api POST "$PRODUCTS_URL" "$CREATE_JSON")"
CODE="$(echo "$RESP" | tail -n1)"
if [[ "$CODE" == "409" ]]; then
  assert_result "PTC-01b 重複建立回傳 409 Conflict" "true" "Status=$CODE"
else
  assert_result "PTC-01b 重複建立回傳 409 Conflict" "false" "Status=$CODE"
fi

# PTC-02: 旁路緩存讀取
RESP1="$(call_api GET "${PRODUCTS_URL}/${PROD_MAIN}")"
RESP2="$(call_api GET "${PRODUCTS_URL}/${PROD_MAIN}")"
CODE1="$(echo "$RESP1" | tail -n1)"
CODE2="$(echo "$RESP2" | tail -n1)"
if [[ "$CODE1" == "200" && "$CODE2" == "200" ]]; then
  assert_result "PTC-02 旁路緩存連續查詢回傳 200" "true" "1st=$CODE1, 2nd=$CODE2"
else
  assert_result "PTC-02 旁路緩存連續查詢回傳 200" "false" "1st=$CODE1, 2nd=$CODE2"
fi

# PTC-03: 防快取穿透 404
RESP="$(call_api GET "${PRODUCTS_URL}/${PROD_MISSING}")"
CODE="$(echo "$RESP" | tail -n1)"
if [[ "$CODE" == "404" ]]; then
  assert_result "PTC-03 查無商品回傳 404（寫入空值哨兵）" "true" "Status=$CODE"
else
  assert_result "PTC-03 查無商品回傳 404（寫入空值哨兵）" "false" "Status=$CODE"
fi

# PTC-04: 新建商品清除空值哨兵
call_api POST "$PRODUCTS_URL" "{\"productId\":\"${PROD_MISSING}\",\"name\":\"新上架耳機\",\"description\":\"新商品\",\"price\":7490.00,\"initialStock\":20}" >/dev/null
RESP="$(call_api GET "${PRODUCTS_URL}/${PROD_MISSING}")"
CODE="$(echo "$RESP" | tail -n1)"
BODY="$(echo "$RESP" | sed '$d')"
if [[ "$CODE" == "200" && "$BODY" == *"\"availableStock\":20"* ]]; then
  assert_result "PTC-04 新建商品後立即清除空值哨兵" "true" "Status=$CODE"
else
  assert_result "PTC-04 新建商品後立即清除空值哨兵" "false" "Status=$CODE, Body=$BODY"
fi

# PTC-05: 防快取擊穿 50 併發查詢
if [[ "$SKIP_REDIS_CHECKS" != "true" ]]; then
  redis_cmd DEL "cache:product:detail:${PROD_MAIN}" >/dev/null
fi
TMP_HOT="$(mktemp)"
for _ in $(seq 1 50); do
  (curl -sS -o /dev/null -w "%{http_code}\n" "${PRODUCTS_URL}/${PROD_MAIN}" >> "$TMP_HOT") &
done
wait
OK_50="$(grep -c "^200$" "$TMP_HOT" || true)"
rm -f "$TMP_HOT"
if [[ "$OK_50" -eq 50 ]]; then
  assert_result "PTC-05 50 併發防快取擊穿全數成功" "true" "Success=$OK_50/50"
else
  assert_result "PTC-05 50 併發防快取擊穿全數成功" "false" "Success=$OK_50/50"
fi

# PTC-06: 動靜分離整合秒殺扣減 + 負數歸零
call_api POST "$PRODUCTS_URL" "{\"productId\":\"${PROD_FLASH}\",\"name\":\"限量公仔\",\"description\":\"限量 3 隻\",\"price\":5000.00,\"initialStock\":3}" >/dev/null
call_api GET "${PRODUCTS_URL}/${PROD_FLASH}" >/dev/null
for i in $(seq 1 5); do
  call_api POST "$FLASHSALE_URL" "{\"userId\":\"USER-SH-FLASH-${RUN_ID}-${i}\",\"productId\":\"${PROD_FLASH}\"}" >/dev/null
done
RESP="$(call_api GET "${PRODUCTS_URL}/${PROD_FLASH}/stock")"
CODE="$(echo "$RESP" | tail -n1)"
BODY="$(echo "$RESP" | sed '$d')"
if [[ "$CODE" == "200" && "$BODY" == *"\"availableStock\":0"* && "$BODY" == *"\"soldOut\":true"* ]]; then
  assert_result "PTC-06 秒殺售完後動態庫存正規化為 0" "true" "Body=$BODY"
else
  assert_result "PTC-06 秒殺售完後動態庫存正規化為 0" "false" "Status=$CODE, Body=$BODY"
fi

# PTC-07: 更新靜態資訊不干擾即時庫存
call_api POST "$PRODUCTS_URL" "{\"productId\":\"${PROD_UPD}\",\"name\":\"限量鍵盤\",\"description\":\"機械軸\",\"price\":1000.00,\"initialStock\":10}" >/dev/null
call_api GET "${PRODUCTS_URL}/${PROD_UPD}" >/dev/null
for i in $(seq 1 3); do
  call_api POST "$FLASHSALE_URL" "{\"userId\":\"USER-SH-UPD-${RUN_ID}-${i}\",\"productId\":\"${PROD_UPD}\"}" >/dev/null
done
call_api PUT "${PRODUCTS_URL}/${PROD_UPD}" "{\"name\":\"限量鍵盤 Pro\",\"description\":\"升級版\",\"price\":899.00,\"status\":\"ACTIVE\"}" >/dev/null
RESP="$(call_api GET "${PRODUCTS_URL}/${PROD_UPD}")"
BODY="$(echo "$RESP" | sed '$d')"
if [[ "$BODY" == *"限量鍵盤 Pro"* && "$BODY" == *"\"availableStock\":7"* ]]; then
  assert_result "PTC-07 更新靜態詳情不干擾即時庫存 7" "true" "Body=$BODY"
else
  assert_result "PTC-07 更新靜態詳情不干擾即時庫存 7" "false" "Body=$BODY"
fi

# PTC-08: 顯式補貨預熱
RESP="$(call_api POST "${PRODUCTS_URL}/${PROD_FLASH}/stock/warmup" "{\"stock\":30}")"
CODE="$(echo "$RESP" | tail -n1)"
BODY="$(echo "$RESP" | sed '$d')"
if [[ "$CODE" == "200" && "$BODY" == *"\"availableStock\":30"* ]]; then
  assert_result "PTC-08 顯式預熱補貨為 30" "true" "Body=$BODY"
else
  assert_result "PTC-08 顯式預熱補貨為 30" "false" "Status=$CODE, Body=$BODY"
fi

# PTC-09: 參數檢核 400
RESP="$(call_api POST "$PRODUCTS_URL" "{\"productId\":\"\",\"name\":\"   \",\"price\":-10,\"initialStock\":-5}")"
CODE="$(echo "$RESP" | tail -n1)"
if [[ "$CODE" == "400" ]]; then
  assert_result "PTC-09 非法參數回傳 400 Validation Failed" "true" "Status=$CODE"
else
  assert_result "PTC-09 非法參數回傳 400 Validation Failed" "false" "Status=$CODE"
fi

echo "============================================================"
echo " 測試總結：通過 ${PASSED} / 失敗 ${FAILED}"
echo "============================================================"
if [[ "$FAILED" -gt 0 ]]; then
  exit 1
fi
