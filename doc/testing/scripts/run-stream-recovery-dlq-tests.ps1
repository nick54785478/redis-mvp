<#
.SYNOPSIS
    Redis Stream 三層重試、PEL 補償與死信佇列（DLQ）自動化測試腳本
.DESCRIPTION
    支援四種執行模式：
      - unit        : 執行無外部依賴純單元測試 (FlashSaleOrderConsumerRecoveryUnitTest)
      - integration : 執行實機 MySQL + Redis 整合測試 (FlashSaleOrderConsumerRecoveryIntegrationTest)
      - live        : 直接透過內建 .NET TcpClient RESP 協定對運行中應用注入 Pending 與毒藥訊息，
                      驗證 BL-02 跨實例搶佔與 BL-03 轉發死信佇列 (stream:dlq:orders)
      - all         : 依序執行 unit 與 integration
.EXAMPLE
    .\doc\testing\scripts\run-stream-recovery-dlq-tests.ps1 -Mode unit
.EXAMPLE
    .\doc\testing\scripts\run-stream-recovery-dlq-tests.ps1 -Mode integration
.EXAMPLE
    .\doc\testing\scripts\run-stream-recovery-dlq-tests.ps1 -Mode live -WaitTimeoutSeconds 25
#>
param(
    [ValidateSet("unit", "integration", "live", "all")]
    [string]$Mode = "unit",
    [string]$RedisHost = "localhost",
    [int]$RedisPort = 6379,
    [string]$RedisPassword = "0935",
    [string]$StreamKey = "stream:outbound:orders",
    [string]$DlqStreamKey = "stream:dlq:orders",
    [string]$GroupName = "order-service-group",
    [int]$WaitTimeoutSeconds = 90
)

$ErrorActionPreference = "Stop"
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8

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
            $buf = New-Object byte[] 16384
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

function Get-RedisIntValue([string[]]$CmdArgs) {
    $raw = Invoke-RedisResp $CmdArgs
    $lines = $raw -split "`r?`n"
    foreach ($line in $lines) {
        if ($line.StartsWith(":")) {
            return [long]$line.Substring(1)
        }
    }
    return 0L
}

function Invoke-UnitMode {
    Write-Section "Mode: unit — 執行無外部依賴三層重試與 DLQ 單元測試"
    & .\mvnw.cmd test "-Dtest=FlashSaleOrderConsumerRecoveryUnitTest"
    Assert-Condition "RDLQ-05 FlashSaleOrderConsumerRecoveryUnitTest 全數通過" ($LASTEXITCODE -eq 0) "ExitCode=$LASTEXITCODE"
}

function Invoke-IntegrationMode {
    Write-Section "Mode: integration — 執行實機 MySQL + Redis 三層補償整合測試"
    & .\mvnw.cmd test "-Dtest=FlashSaleOrderConsumerRecoveryIntegrationTest"
    Assert-Condition "RDLQ-01~04 FlashSaleOrderConsumerRecoveryIntegrationTest 全數通過" ($LASTEXITCODE -eq 0) "ExitCode=$LASTEXITCODE"
}

function Invoke-LiveMode {
    Write-Section "Mode: live — 活體注入模擬當機 Pending (BL-02) 與毒藥訊息 (BL-03)"
    Write-Host "提示：請確認 Spring Boot 應用已啟動（建議使用 --app.stream.order.claim-min-idle-time=3s --app.stream.order.claim-interval=2s --app.stream.order.max-retries=2 加速觀察）。" -ForegroundColor Yellow

    $runTag = (Get-Date -Format "yyyyMMddHHmmss")
    $eventId = [guid]::NewGuid().ToString()
    $userId = "USER-LIVE-RECOVERY-$runTag"
    $productId = "PROD-APPLE-WATCH"
    $nowIso = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ")

    # 1. 記錄注入前的 DLQ 長度
    $dlqBefore = Get-RedisIntValue @("XLEN", $DlqStreamKey)
    Write-Host "注入前 DLQ ($DlqStreamKey) 長度: $dlqBefore" -ForegroundColor DarkGray

    # 2. 注入一筆有效建單事件，並立即由模擬下線實例 dead-live-node-01 領走但不 ACK (驗證 BL-02)
    Write-Host "[1/2] 注入有效建單事件 (EventID=$eventId, User=$userId) 並模擬 dead-live-node-01 領走未 ACK..." -ForegroundColor Yellow
    $validRaw = Invoke-RedisResp @(
        "XADD", $StreamKey, "*",
        "eventId", $eventId,
        "eventType", "FlashSaleOrderCreated",
        "tenantId", "TENANT-DEFAULT",
        "occurredAt", $nowIso,
        "userId", $userId,
        "productId", $productId
    )
    # 立即模擬故障實例讀走進入 PEL
    try {
        [void](Invoke-RedisResp @("XREADGROUP", "GROUP", $GroupName, "dead-live-node-01", "COUNT", "1", "STREAMS", $StreamKey, ">"))
    } catch {
        Write-Host "       提醒：若主 Consumer 已搶先讀走該新訊息，訊息會直接被正常消費。" -ForegroundColor DarkGray
    }

    # 3. 注入一筆毒藥訊息（缺少必填欄位），等待補償重試達上限後自動轉發 DLQ (驗證 BL-03)
    $poisonMarker = "POISON-LIVE-$runTag"
    Write-Host "[2/2] 注入毒藥訊息 (marker=$poisonMarker)，等待重試達上限自動進入 DLQ..." -ForegroundColor Yellow
    [void](Invoke-RedisResp @("XADD", $StreamKey, "*", "corruptedField", $poisonMarker))

    # 輪詢等待：群組 Pending 歸零 且 DLQ 長度增加 >= 1
    $deadline = (Get-Date).AddSeconds($WaitTimeoutSeconds)
    $dlqGrew = $false
    $pelZero = $false
    $dlqAfter = $dlqBefore
    $pelCount = -1

    while ((Get-Date) -lt $deadline) {
        Start-Sleep -Seconds 2
        $dlqAfter = Get-RedisIntValue @("XLEN", $DlqStreamKey)
        $pelCount = Get-RedisIntValue @("XPENDING", $StreamKey, $GroupName)
        Write-Host "       監控中... PEL=$pelCount, DLQ=$dlqAfter (原=$dlqBefore)" -ForegroundColor DarkGray
        if ($dlqAfter -gt $dlqBefore -and $pelCount -eq 0) {
            $dlqGrew = $true
            $pelZero = $true
            break
        }
    }

    Assert-Condition "BL-02/03 原群組 PEL 最終應歸零" $pelZero "PEL=$pelCount"
    Assert-Condition "BL-03 毒藥訊息超過重試上限應進入死信佇列 ($DlqStreamKey)" $dlqGrew "DLQ Before=$dlqBefore, After=$dlqAfter"

    if ($dlqGrew) {
        $latestDlq = Invoke-RedisResp @("XREVRANGE", $DlqStreamKey, "+", "-", "COUNT", "1")
        $containsMarker = $latestDlq.Contains($poisonMarker)
        Assert-Condition "BL-03 死信紀錄應保留原始毒藥 Payload ($poisonMarker)" $containsMarker "Matched=$containsMarker"
    }

    Write-Host ""
    Write-Host "MySQL 落庫驗證 SQL (檢查有效補償事件 $eventId 是否已安全落庫)：" -ForegroundColor Cyan
    Write-Host "  SELECT id, order_id, user_id, product_id, status FROM redis_flash_sale.flash_sale_orders WHERE user_id = '$userId';" -ForegroundColor DarkGray
}

switch ($Mode) {
    "unit"        { Invoke-UnitMode }
    "integration" { Invoke-IntegrationMode }
    "live"        { Invoke-LiveMode }
    "all"         { Invoke-UnitMode; Invoke-IntegrationMode }
}

Write-Section "測試總結 (Mode=$Mode)"
Write-Host "通過: $script:Passed, 失敗: $script:Failed" -ForegroundColor $(if ($script:Failed -eq 0) { "Green" } else { "Red" })

if ($script:Failed -gt 0) {
    exit 1
}
