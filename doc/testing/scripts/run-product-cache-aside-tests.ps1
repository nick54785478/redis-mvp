<#
.SYNOPSIS
    Product 動靜分離與旁路緩存 API 自動化測試腳本 (涵蓋 PTC-01 ~ PTC-09)
.DESCRIPTION
    針對 /api/v1/products 執行建立預熱、旁路緩存與隨機 TTL、空值哨兵防穿透、
    50 併發防擊穿、動靜分離整合秒殺扣減、更新靜態快取淘汰、顯式預熱補貨與參數檢核。
.EXAMPLE
    .\doc\testing\scripts\run-product-cache-aside-tests.ps1
.EXAMPLE
    .\doc\testing\scripts\run-product-cache-aside-tests.ps1 -BaseUrl "http://localhost:8080" -RedisPassword "0935"
#>
param(
    [string]$BaseUrl = "http://localhost:8080",
    [string]$RedisHost = "localhost",
    [int]$RedisPort = 6379,
    [string]$RedisPassword = "0935",
    [switch]$SkipRedisChecks
)

$ErrorActionPreference = "Stop"
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8

Add-Type -AssemblyName System.Net.Http

$productsUrl = "$($BaseUrl.TrimEnd('/'))/api/v1/products"
$flashSaleUrl = "$($BaseUrl.TrimEnd('/'))/api/v1/flash-sales/purchase"
$runId = (Get-Date -Format "yyyyMMddHHmmss")

$script:Passed = 0
$script:Failed = 0

function Write-Section([string]$Title) {
    Write-Host ""
    Write-Host "============================================================" -ForegroundColor Cyan
    Write-Host " $Title" -ForegroundColor Cyan
    Write-Host "============================================================" -ForegroundColor Cyan
}

function Assert-Condition([string]$Name, [bool]$Condition, [string]$Detail) {
    if ($Condition) {
        $script:Passed++
        Write-Host "[PASS] $Name" -ForegroundColor Green
    } else {
        $script:Failed++
        Write-Host "[FAIL] $Name" -ForegroundColor Red
    }
    if ($Detail) {
        Write-Host "       $Detail" -ForegroundColor DarkGray
    }
}

function Invoke-RedisResp([string[]]$CmdArgs) {
    if ($SkipRedisChecks) {
        return $null
    }

    $client = New-Object System.Net.Sockets.TcpClient
    try {
        $async = $client.BeginConnect($RedisHost, $RedisPort, $null, $null)
        if (-not $async.AsyncWaitHandle.WaitOne(3000, $false)) {
            throw "Redis 連線逾時 ($RedisHost`:$RedisPort)"
        }
        $client.EndConnect($async)
        $stream = $client.GetStream()
        $stream.ReadTimeout = 5000
        $stream.WriteTimeout = 5000

        $send = {
            param([string[]]$a)
            $sb = New-Object System.Text.StringBuilder
            [void]$sb.Append("*$($a.Count)`r`n")
            foreach ($x in $a) {
                $b = [System.Text.Encoding]::UTF8.GetBytes($x)
                [void]$sb.Append("`$$($b.Length)`r`n$x`r`n")
            }
            $req = [System.Text.Encoding]::UTF8.GetBytes($sb.ToString())
            $stream.Write($req, 0, $req.Length)
            $stream.Flush()
            $buf = New-Object byte[] 4096
            $n = $stream.Read($buf, 0, $buf.Length)
            $resp = [System.Text.Encoding]::UTF8.GetString($buf, 0, $n)
            if ($resp.StartsWith("-")) {
                throw "Redis 回傳錯誤: $($resp.Trim())"
            }
            return $resp.Trim()
        }

        if (-not [string]::IsNullOrEmpty($RedisPassword)) {
            [void](& $send @("AUTH", $RedisPassword))
        }
        return (& $send $CmdArgs)
    }
    finally {
        $client.Close()
    }
}

function Get-RedisInt([string[]]$CmdArgs) {
    $raw = Invoke-RedisResp $CmdArgs
    if ($null -eq $raw) { return $null }
    if ($raw.StartsWith(":")) {
        return [long]$raw.Substring(1)
    }
    $lines = $raw -split "`r?`n"
    if ($lines.Count -ge 2) {
        return [long]$lines[1]
    }
    return $null
}

$httpClient = New-Object System.Net.Http.HttpClient
$httpClient.Timeout = [TimeSpan]::FromSeconds(15)

function Invoke-HttpJson([string]$Method, [string]$Url, [string]$JsonBody = "") {
    $req = New-Object System.Net.Http.HttpRequestMessage((New-Object System.Net.Http.HttpMethod($Method)), $Url)
    if (-not [string]::IsNullOrEmpty($JsonBody)) {
        $req.Content = New-Object System.Net.Http.StringContent($JsonBody, [System.Text.Encoding]::UTF8, "application/json")
    }
    $resp = $httpClient.SendAsync($req).GetAwaiter().GetResult()
    return [PSCustomObject]@{
        StatusCode = [int]$resp.StatusCode
        Body       = $resp.Content.ReadAsStringAsync().GetAwaiter().GetResult()
    }
}

try {
    Write-Section "Product 動靜分離與旁路緩存 API 測試開始 ($productsUrl)"

    $prodMain = "PROD-API-$runId-001"
    $prodMissing = "PROD-API-$runId-MISSING"
    $prodFlash = "PROD-API-$runId-FLASH"
    $prodUpd = "PROD-API-$runId-UPD"

    # ------------------------------------------------------------------
    # PTC-01: 建立商品 + 自動預熱庫存 + 重複建立 409
    # ------------------------------------------------------------------
    Write-Section "PTC-01: 建立商品、自動預熱庫存與重複衝突檢核"
    $createBody = @{
        productId    = $prodMain
        name         = "Apple Watch Ultra 2"
        description  = "鈦金屬限量秒殺版"
        price        = 27900.00
        initialStock = 50
    } | ConvertTo-Json -Compress

    $resCreate = Invoke-HttpJson "POST" $productsUrl $createBody
    $createJson = if ($resCreate.StatusCode -eq 201) { $resCreate.Body | ConvertFrom-Json } else { $null }
    Assert-Condition "PTC-01a 建立商品應回傳 201 並自動預熱庫存 50" ($resCreate.StatusCode -eq 201 -and $null -ne $createJson -and $createJson.availableStock -eq 50 -and $createJson.soldOut -eq $false) "Status=$($resCreate.StatusCode), Body=$($resCreate.Body)"

    $resDup = Invoke-HttpJson "POST" $productsUrl $createBody
    Assert-Condition "PTC-01b 重複建立相同 productId 應回傳 409 Conflict" ($resDup.StatusCode -eq 409 -and $resDup.Body -match "Conflict") "Status=$($resDup.StatusCode), Body=$($resDup.Body)"

    # ------------------------------------------------------------------
    # PTC-02: 旁路緩存讀取 + 防雪崩隨機 TTL (600~780s)
    # ------------------------------------------------------------------
    Write-Section "PTC-02: 旁路緩存讀取與防雪崩隨機 TTL"
    $resGet1 = Invoke-HttpJson "GET" "$productsUrl/$prodMain"
    $resGet2 = Invoke-HttpJson "GET" "$productsUrl/$prodMain"
    Assert-Condition "PTC-02a 連續兩次查詢皆回傳 200 且資料一致" ($resGet1.StatusCode -eq 200 -and $resGet2.StatusCode -eq 200 -and $resGet2.Body -match "Apple Watch Ultra 2") "1st=$($resGet1.StatusCode), 2nd=$($resGet2.StatusCode)"

    if (-not $SkipRedisChecks) {
        $ttl = Get-RedisInt @("TTL", "cache:product:detail:$prodMain")
        Assert-Condition "PTC-02b 靜態快取 TTL 應落在防雪崩隨機區間 (600~780s)" ($ttl -ge 595 -and $ttl -le 780) "TTL=$ttl s"
    }

    # ------------------------------------------------------------------
    # PTC-03: 防快取穿透 (空值哨兵快取, 404 + TTL <= 60s)
    # ------------------------------------------------------------------
    Write-Section "PTC-03: 防快取穿透 (空值哨兵快取)"
    $resMiss1 = Invoke-HttpJson "GET" "$productsUrl/$prodMissing"
    $resMiss2 = Invoke-HttpJson "GET" "$productsUrl/$prodMissing"
    Assert-Condition "PTC-03a 查無商品應回傳 404 Not Found" ($resMiss1.StatusCode -eq 404 -and $resMiss2.StatusCode -eq 404) "1st=$($resMiss1.StatusCode), 2nd=$($resMiss2.StatusCode), Body=$($resMiss1.Body)"

    if (-not $SkipRedisChecks) {
        $nullTtl = Get-RedisInt @("TTL", "cache:product:detail:$prodMissing")
        Assert-Condition "PTC-03b 空值哨兵快取應存在且 TTL <= 60s" ($nullTtl -gt 0 -and $nullTtl -le 60) "NullSentinel TTL=$nullTtl s"
    }

    # ------------------------------------------------------------------
    # PTC-04: 新建商品立即清除殘留空值哨兵
    # ------------------------------------------------------------------
    Write-Section "PTC-04: 建立商品自動清除殘留空值哨兵"
    $createMissingBody = @{
        productId    = $prodMissing
        name         = "新上架耳機"
        description  = "原本不存在的新商品"
        price        = 7490.00
        initialStock = 20
    } | ConvertTo-Json -Compress

    $resCreateMissing = Invoke-HttpJson "POST" $productsUrl $createMissingBody
    $resGetNew = Invoke-HttpJson "GET" "$productsUrl/$prodMissing"
    $newJson = if ($resGetNew.StatusCode -eq 200) { $resGetNew.Body | ConvertFrom-Json } else { $null }
    Assert-Condition "PTC-04 新建商品後空值哨兵清除，立即查詢應回傳 200 與庫存 20" ($resCreateMissing.StatusCode -eq 201 -and $resGetNew.StatusCode -eq 200 -and $null -ne $newJson -and $newJson.availableStock -eq 20) "Create=$($resCreateMissing.StatusCode), Get=$($resGetNew.StatusCode), Body=$($resGetNew.Body)"

    # ------------------------------------------------------------------
    # PTC-05: 防快取擊穿 (50 併發查詢過期熱點商品)
    # ------------------------------------------------------------------
    Write-Section "PTC-05: 防快取擊穿 (50 併發查詢過期熱點商品)"
    if (-not $SkipRedisChecks) {
        [void](Invoke-RedisResp @("DEL", "cache:product:detail:$prodMain"))
    }
    $tasks = New-Object System.Collections.Generic.List[System.Threading.Tasks.Task[System.Net.Http.HttpResponseMessage]]
    for ($i = 0; $i -lt 50; $i++) {
        $tasks.Add($httpClient.GetAsync("$productsUrl/$prodMain"))
    }
    [System.Threading.Tasks.Task]::WaitAll($tasks.ToArray())

    $concurResults = @()
    foreach ($t in $tasks) {
        $r = $t.Result
        $concurResults += [PSCustomObject]@{
            Status = [int]$r.StatusCode
            Body   = $r.Content.ReadAsStringAsync().GetAwaiter().GetResult()
        }
    }
    $ok50 = @($concurResults | Where-Object { $_.Status -eq 200 -and $_.Body -match "Apple Watch Ultra 2" }).Count
    Assert-Condition "PTC-05 50 併發查詢過期熱點商品應全數成功 (可於 App Console 確認僅查 DB 1 次)" ($ok50 -eq 50) "Success=$ok50 / 50"

    # ------------------------------------------------------------------
    # PTC-06: 動靜分離整合秒殺扣減 + 負數庫存歸零
    # ------------------------------------------------------------------
    Write-Section "PTC-06: 動靜分離整合秒殺扣減與負數庫存歸零"
    $flashCreateBody = @{
        productId    = $prodFlash
        name         = "限量公仔"
        description  = "全球限量 3 隻"
        price        = 5000.00
        initialStock = 3
    } | ConvertTo-Json -Compress
    [void](Invoke-HttpJson "POST" $productsUrl $flashCreateBody)
    [void](Invoke-HttpJson "GET" "$productsUrl/$prodFlash")

    $buyOk = 0
    $buySoldOut = 0
    for ($i = 1; $i -le 5; $i++) {
        $buyPayload = @{ userId = "USER-API-FLASH-$runId-$i"; productId = $prodFlash } | ConvertTo-Json -Compress
        $buyRes = Invoke-HttpJson "POST" $flashSaleUrl $buyPayload
        if ($buyRes.Body -match "搶購成功") { $buyOk++ }
        elseif ($buyRes.Body -match "已售完") { $buySoldOut++ }
    }

    $resFlashDetail = Invoke-HttpJson "GET" "$productsUrl/$prodFlash"
    $resFlashStock = Invoke-HttpJson "GET" "$productsUrl/$prodFlash/stock"
    $flashDetailJson = $resFlashDetail.Body | ConvertFrom-Json
    $flashStockJson = $resFlashStock.Body | ConvertFrom-Json
    $staticCacheStillExists = if (-not $SkipRedisChecks) { (Get-RedisInt @("EXISTS", "cache:product:detail:$prodFlash")) -eq 1 } else { $true }

    Assert-Condition "PTC-06 秒殺 5 搶 3 後詳情與庫存端點皆正規化為 0 / soldOut=true，且靜態快取未失效" ($buyOk -eq 3 -and $buySoldOut -eq 2 -and $flashDetailJson.availableStock -eq 0 -and $flashDetailJson.soldOut -eq $true -and $flashStockJson.availableStock -eq 0 -and $staticCacheStillExists) "BuyOk=$buyOk, SoldOut=$buySoldOut, DetailStock=$($flashDetailJson.availableStock), StaticCacheExists=$staticCacheStillExists"

    # ------------------------------------------------------------------
    # PTC-07: 更新靜態商品資訊 (僅淘汰靜態快取，不干擾進行中庫存)
    # ------------------------------------------------------------------
    Write-Section "PTC-07: 更新靜態商品資訊不影響進行中即時庫存"
    $updCreateBody = @{
        productId    = $prodUpd
        name         = "限量鍵盤"
        description  = "機械軸"
        price        = 1000.00
        initialStock = 10
    } | ConvertTo-Json -Compress
    [void](Invoke-HttpJson "POST" $productsUrl $updCreateBody)
    [void](Invoke-HttpJson "GET" "$productsUrl/$prodUpd")

    for ($i = 1; $i -le 3; $i++) {
        $buyPayload = @{ userId = "USER-API-UPD-$runId-$i"; productId = $prodUpd } | ConvertTo-Json -Compress
        [void](Invoke-HttpJson "POST" $flashSaleUrl $buyPayload)
    }

    $updBody = @{
        name        = "限量鍵盤 Pro"
        description = "升級熱插拔軸體"
        price       = 899.00
        status      = "ACTIVE"
    } | ConvertTo-Json -Compress
    $resUpd = Invoke-HttpJson "PUT" "$productsUrl/$prodUpd" $updBody
    $cacheDeleted = if (-not $SkipRedisChecks) { (Get-RedisInt @("EXISTS", "cache:product:detail:$prodUpd")) -eq 0 } else { $true }
    $resUpdGet = Invoke-HttpJson "GET" "$productsUrl/$prodUpd"
    $updGetJson = $resUpdGet.Body | ConvertFrom-Json

    Assert-Condition "PTC-07 更新後靜態快取已淘汰、新價格生效且即時庫存仍維持 7" ($resUpd.StatusCode -eq 200 -and $cacheDeleted -and $updGetJson.name -eq "限量鍵盤 Pro" -and $updGetJson.price -eq 899 -and $updGetJson.availableStock -eq 7) "CacheDeleted=$cacheDeleted, Name=$($updGetJson.name), Price=$($updGetJson.price), Stock=$($updGetJson.availableStock)"

    # ------------------------------------------------------------------
    # PTC-08: 顯式預熱／補貨重置庫存
    # ------------------------------------------------------------------
    Write-Section "PTC-08: 顯式預熱／補貨重置庫存"
    $warmupBody = @{ stock = 30 } | ConvertTo-Json -Compress
    $resWarmup = Invoke-HttpJson "POST" "$productsUrl/$prodFlash/stock/warmup" $warmupBody
    $warmupJson = if ($resWarmup.StatusCode -eq 200) { $resWarmup.Body | ConvertFrom-Json } else { $null }
    Assert-Condition "PTC-08 補貨預熱為 30 後即時庫存應立即變為 30 且 soldOut=false" ($resWarmup.StatusCode -eq 200 -and $null -ne $warmupJson -and $warmupJson.availableStock -eq 30 -and $warmupJson.soldOut -eq $false) "Status=$($resWarmup.StatusCode), Body=$($resWarmup.Body)"

    # ------------------------------------------------------------------
    # PTC-09: 參數驗證失敗 (HTTP 400)
    # ------------------------------------------------------------------
    Write-Section "PTC-09: 請求參數驗證失敗 (HTTP 400)"
    $badBody = @{
        productId    = ""
        name         = "   "
        description  = "無效資料"
        price        = -10
        initialStock = -5
    } | ConvertTo-Json -Compress
    $resBad = Invoke-HttpJson "POST" $productsUrl $badBody
    Assert-Condition "PTC-09 非法參數應回傳 400 Validation Failed" ($resBad.StatusCode -eq 400 -and $resBad.Body -match "Validation Failed") "Status=$($resBad.StatusCode), Body=$($resBad.Body)"

    Write-Section "測試總結"
    Write-Host "通過: $script:Passed, 失敗: $script:Failed" -ForegroundColor $(if ($script:Failed -eq 0) { "Green" } else { "Red" })
    Write-Host "MySQL: localhost:3306 / redis_flash_sale (可查詢 products 與 flash_sale_orders)" -ForegroundColor Cyan

    if ($script:Failed -gt 0) {
        exit 1
    }
}
finally {
    $httpClient.Dispose()
}
