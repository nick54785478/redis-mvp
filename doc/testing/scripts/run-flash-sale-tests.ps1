<#
.SYNOPSIS
    Flash Sale API 自動化測試腳本 (涵蓋 TC-01 ~ TC-07)
.DESCRIPTION
    針對 POST /api/v1/flash-sales/purchase 執行參數驗證、正常搶購、防重購買、
    AOP 限流、售完檢核與高併發防超賣測試，並輸出 PASS/FAIL 摘要報告。
.EXAMPLE
    .\doc\testing\scripts\run-flash-sale-tests.ps1
.EXAMPLE
    .\doc\testing\scripts\run-flash-sale-tests.ps1 -BaseUrl "http://localhost:8080" -RedisPassword "0935"
.EXAMPLE
    .\doc\testing\scripts\run-flash-sale-tests.ps1 -RedisDockerContainer "redis"
#>
param(
    [string]$BaseUrl = "http://localhost:8080",
    [string]$RedisHost = "localhost",
    [int]$RedisPort = 6379,
    [string]$RedisPassword = "0935",
    [string]$RedisDockerContainer = "",
    [switch]$SkipRedisInit
)

$ErrorActionPreference = "Stop"
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8

Add-Type -AssemblyName System.Net.Http

$endpoint = "$($BaseUrl.TrimEnd('/'))/api/v1/flash-sales/purchase"
$runSuffix = (Get-Date -Format "yyyyMMddHHmmss")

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

function Invoke-RedisTcpCmd([string[]]$RedisArgs) {
    $client = New-Object System.Net.Sockets.TcpClient
    try {
        $client.Connect($RedisHost, $RedisPort)
        $stream = $client.GetStream()
        $stream.ReadTimeout = 5000
        $stream.WriteTimeout = 5000

        $sendResp = {
            param([string[]]$cmdArgs)
            $sb = New-Object System.Text.StringBuilder
            [void]$sb.Append("*$($cmdArgs.Count)`r`n")
            foreach ($arg in $cmdArgs) {
                $argBytes = [System.Text.Encoding]::UTF8.GetBytes($arg)
                [void]$sb.Append("`$$($argBytes.Length)`r`n$arg`r`n")
            }
            $reqBytes = [System.Text.Encoding]::UTF8.GetBytes($sb.ToString())
            $stream.Write($reqBytes, 0, $reqBytes.Length)
            $stream.Flush()

            $buf = New-Object byte[] 4096
            $read = $stream.Read($buf, 0, $buf.Length)
            $respText = [System.Text.Encoding]::UTF8.GetString($buf, 0, $read)
            if ($respText.StartsWith("-")) {
                throw "Redis 回傳錯誤: $($respText.Trim())"
            }
            return $respText
        }

        if (-not [string]::IsNullOrEmpty($RedisPassword)) {
            [void](& $sendResp @("AUTH", $RedisPassword))
        }
        [void](& $sendResp $RedisArgs)
    }
    finally {
        $client.Close()
    }
}

function Invoke-RedisCmd([string[]]$RedisArgs) {
    if ($SkipRedisInit) {
        return
    }

    $authArgs = @()
    if (-not [string]::IsNullOrEmpty($RedisPassword)) {
        $authArgs = @("-a", $RedisPassword, "--no-auth-warning")
    }

    if (-not [string]::IsNullOrEmpty($RedisDockerContainer)) {
        & docker exec $RedisDockerContainer redis-cli @authArgs @RedisArgs | Out-Null
        if ($LASTEXITCODE -ne 0) {
            throw "執行 docker redis-cli 失敗: $($RedisArgs -join ' ')"
        }
        return
    }

    $redisCli = Get-Command "redis-cli" -ErrorAction SilentlyContinue
    if ($null -ne $redisCli) {
        & redis-cli -h $RedisHost -p $RedisPort @authArgs @RedisArgs | Out-Null
        if ($LASTEXITCODE -ne 0) {
            throw "執行 redis-cli 失敗: $($RedisArgs -join ' ')"
        }
        return
    }

    # 若本機未安裝 redis-cli，自動改用 .NET TcpClient 直接透過 RESP 協定連線 Redis
    Invoke-RedisTcpCmd $RedisArgs
}

$httpClient = New-Object System.Net.Http.HttpClient
$httpClient.Timeout = [TimeSpan]::FromSeconds(15)

function Invoke-PurchaseApi([string]$JsonPayload) {
    $content = New-Object System.Net.Http.StringContent($JsonPayload, [System.Text.Encoding]::UTF8, "application/json")
    $response = $httpClient.PostAsync($endpoint, $content).GetAwaiter().GetResult()
    $statusCode = [int]$response.StatusCode
    $body = $response.Content.ReadAsStringAsync().GetAwaiter().GetResult()
    return [PSCustomObject]@{
        StatusCode = $statusCode
        Body       = $body
    }
}

function Invoke-ConcurrentPurchase([string[]]$Payloads) {
    $tasks = New-Object System.Collections.Generic.List[System.Threading.Tasks.Task[System.Net.Http.HttpResponseMessage]]
    foreach ($payload in $Payloads) {
        $content = New-Object System.Net.Http.StringContent($payload, [System.Text.Encoding]::UTF8, "application/json")
        $tasks.Add($httpClient.PostAsync($endpoint, $content))
    }

    [System.Threading.Tasks.Task]::WaitAll($tasks.ToArray())

    $results = @()
    foreach ($task in $tasks) {
        $resp = $task.Result
        $results += [PSCustomObject]@{
            StatusCode = [int]$resp.StatusCode
            Body       = $resp.Content.ReadAsStringAsync().GetAwaiter().GetResult()
        }
    }
    return $results
}

try {
    Write-Section "Flash Sale API 測試開始 ($endpoint)"

    $prodBasic = "PROD-APPLE-WATCH-$runSuffix"
    $prodSoldOut = "PROD-SOLD-OUT-$runSuffix"
    $prodSingle = "PROD-CONCUR-SINGLE-$runSuffix"
    $prodMulti = "PROD-CONCUR-MULTI-$runSuffix"

    if (-not $SkipRedisInit) {
        Write-Host "初始化測試用 Redis 庫存..." -ForegroundColor Yellow
        Invoke-RedisCmd @("SET", "inventory:$prodBasic", "10")
        Invoke-RedisCmd @("SET", "inventory:$prodSoldOut", "0")
        Invoke-RedisCmd @("SET", "inventory:$prodSingle", "100")
        Invoke-RedisCmd @("SET", "inventory:$prodMulti", "10")
    } else {
        Write-Host "已略過自動 Redis 初始化 (-SkipRedisInit)，請確認庫存鍵已手動建立。" -ForegroundColor Yellow
        $prodBasic = "PROD-APPLE-WATCH"
        $prodSoldOut = "PROD-SOLD-OUT"
        $prodSingle = "PROD-CONCUR-SINGLE"
        $prodMulti = "PROD-CONCUR-MULTI"
    }

    # ------------------------------------------------------------------
    # TC-01: 正常搶購成功
    # ------------------------------------------------------------------
    Write-Section "TC-01: 正常搶購成功"
    $user1 = "USER-001-$runSuffix"
    $res1 = Invoke-PurchaseApi (@{ userId = $user1; productId = $prodBasic } | ConvertTo-Json -Compress)
    Assert-Condition "TC-01 首次搶購應回傳 200 並顯示搶購成功" ($res1.StatusCode -eq 200 -and $res1.Body -match "搶購成功") "Status=$($res1.StatusCode), Body=$($res1.Body)"

    # ------------------------------------------------------------------
    # TC-02: 同使用者重複購買攔截 (等待限流視窗過後)
    # ------------------------------------------------------------------
    Write-Section "TC-02: 同使用者重複購買攔截"
    Start-Sleep -Milliseconds 1200
    $res2 = Invoke-PurchaseApi (@{ userId = $user1; productId = $prodBasic } | ConvertTo-Json -Compress)
    Assert-Condition "TC-02 重複購買應回傳 200 並顯示無法重複購買" ($res2.StatusCode -eq 200 -and $res2.Body -match "無法重複購買") "Status=$($res2.StatusCode), Body=$($res2.Body)"

    # ------------------------------------------------------------------
    # TC-03: 同使用者 1 秒內連點觸發 AOP 限流 (HTTP 429)
    # ------------------------------------------------------------------
    Write-Section "TC-03: 同使用者短時間連點觸發 AOP 限流"
    $userRate = "USER-RATE-$runSuffix"
    $payloadRate = @{ userId = $userRate; productId = $prodBasic } | ConvertTo-Json -Compress
    $resRate1 = Invoke-PurchaseApi $payloadRate
    $resRate2 = Invoke-PurchaseApi $payloadRate
    Assert-Condition "TC-03a 第 1 次請求應成功" ($resRate1.StatusCode -eq 200 -and $resRate1.Body -match "搶購成功") "Status=$($resRate1.StatusCode), Body=$($resRate1.Body)"
    Assert-Condition "TC-03b 第 2 次連點應回傳 429 Too Many Requests" ($resRate2.StatusCode -eq 429 -and $resRate2.Body -match "Too Many Requests") "Status=$($resRate2.StatusCode), Body=$($resRate2.Body)"

    # ------------------------------------------------------------------
    # TC-04: 商品已售完
    # ------------------------------------------------------------------
    Write-Section "TC-04: 商品已售完 (庫存 0)"
    $userSoldOut = "USER-SOLDOUT-$runSuffix"
    $resSoldOut = Invoke-PurchaseApi (@{ userId = $userSoldOut; productId = $prodSoldOut } | ConvertTo-Json -Compress)
    Assert-Condition "TC-04 庫存為 0 應回傳 200 並顯示已售完" ($resSoldOut.StatusCode -eq 200 -and $resSoldOut.Body -match "已售完") "Status=$($resSoldOut.StatusCode), Body=$($resSoldOut.Body)"

    # ------------------------------------------------------------------
    # TC-05: 參數驗證失敗 (HTTP 400)
    # ------------------------------------------------------------------
    Write-Section "TC-05: 請求參數驗證失敗 (HTTP 400)"
    $resBad1 = Invoke-PurchaseApi (@{ userId = ""; productId = $prodBasic } | ConvertTo-Json -Compress)
    Assert-Condition "TC-05a userId 空白應回傳 400 Validation Failed" ($resBad1.StatusCode -eq 400 -and $resBad1.Body -match "使用者 ID 不能為空") "Status=$($resBad1.StatusCode), Body=$($resBad1.Body)"

    $resBad2 = Invoke-PurchaseApi (@{ userId = "USER-VAL"; productId = "   " } | ConvertTo-Json -Compress)
    Assert-Condition "TC-05b productId 空白應回傳 400 Validation Failed" ($resBad2.StatusCode -eq 400 -and $resBad2.Body -match "商品 ID 不能為空") "Status=$($resBad2.StatusCode), Body=$($resBad2.Body)"

    $resBad3 = Invoke-PurchaseApi "{}"
    Assert-Condition "TC-05c 缺少雙欄位應回傳 400 並包含兩個欄位錯誤" ($resBad3.StatusCode -eq 400 -and $resBad3.Body -match "使用者 ID 不能為空" -and $resBad3.Body -match "商品 ID 不能為空") "Status=$($resBad3.StatusCode), Body=$($resBad3.Body)"

    # ------------------------------------------------------------------
    # TC-06: 單一使用者 50 併發連點壓測
    # ------------------------------------------------------------------
    Write-Section "TC-06: 單一使用者 50 併發連點壓測"
    $hackerPayload = @{ userId = "USER-HACKER-$runSuffix"; productId = $prodSingle } | ConvertTo-Json -Compress
    $singlePayloads = @()
    for ($i = 0; $i -lt 50; $i++) { $singlePayloads += $hackerPayload }

    $singleResults = Invoke-ConcurrentPurchase $singlePayloads
    $singleSuccess = @($singleResults | Where-Object { $_.StatusCode -eq 200 -and $_.Body -match "搶購成功" }).Count
    $singleRateLimited = @($singleResults | Where-Object { $_.StatusCode -eq 429 }).Count
    $singleDuplicate = @($singleResults | Where-Object { $_.StatusCode -eq 200 -and $_.Body -match "無法重複購買" }).Count
    Assert-Condition "TC-06 單一使用者 50 併發應精準僅成功 1 次" ($singleSuccess -eq 1 -and ($singleSuccess + $singleRateLimited + $singleDuplicate) -eq 50) "Success=$singleSuccess, RateLimited(429)=$singleRateLimited, Duplicate=$singleDuplicate"

    # ------------------------------------------------------------------
    # TC-07: 100 位不同使用者併發搶 10 件庫存 (防超賣)
    # ------------------------------------------------------------------
    Write-Section "TC-07: 100 人併發搶 10 件庫存 (防超賣)"
    $multiPayloads = @()
    for ($i = 0; $i -lt 100; $i++) {
        $multiPayloads += (@{ userId = "USER-NORMAL-$runSuffix-$i"; productId = $prodMulti } | ConvertTo-Json -Compress)
    }

    $multiResults = Invoke-ConcurrentPurchase $multiPayloads
    $multiSuccess = @($multiResults | Where-Object { $_.StatusCode -eq 200 -and $_.Body -match "搶購成功" }).Count
    $multiSoldOut = @($multiResults | Where-Object { $_.StatusCode -eq 200 -and $_.Body -match "已售完" }).Count
    Assert-Condition "TC-07 100 人搶 10 件應精準 10 人成功、90 人售完" ($multiSuccess -eq 10 -and $multiSoldOut -eq 90) "Success=$multiSuccess, SoldOut=$multiSoldOut"

    Write-Section "測試總結"
    Write-Host "通過: $script:Passed, 失敗: $script:Failed" -ForegroundColor $(if ($script:Failed -eq 0) { "Green" } else { "Red" })
    Write-Host "提示：等待 2 秒後可至 MySQL (redis_flash_sale) 查詢 flash_sale_orders 確認非同步落庫結果。" -ForegroundColor Cyan
    Write-Host "      本次多使用者壓測商品 ID：$prodMulti (預期落庫 10 筆)" -ForegroundColor Cyan

    if ($script:Failed -gt 0) {
        exit 1
    }
}
finally {
    $httpClient.Dispose()
}
