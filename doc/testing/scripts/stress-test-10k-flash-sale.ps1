<#
.SYNOPSIS
    電商秒殺 10,000 人搶 100 件 HTTP 壓力測試腳本
.DESCRIPTION
    自動透過 POST /api/v1/products 建立限量商品並預熱庫存與靜態快取，
    接著以內建高速 C# 非同步 HTTP 壓測引擎（HttpClient + SemaphoreSlim）發射 10,000 位
    獨立使用者的秒殺請求，輸出 TPS、P50/P95/P99 延遲分布、防超賣精準統計與 MySQL 驗證 SQL。
.EXAMPLE
    .\doc\testing\scripts\stress-test-10k-flash-sale.ps1
.EXAMPLE
    .\doc\testing\scripts\stress-test-10k-flash-sale.ps1 -TotalUsers 10000 -Stock 100 -MaxConcurrency 200
#>
param(
    [string]$BaseUrl = "http://localhost:8080",
    [int]$TotalUsers = 10000,
    [int]$Stock = 100,
    [int]$MaxConcurrency = 200
)

$ErrorActionPreference = "Stop"
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8

Add-Type -AssemblyName System.Net.Http

$csharpCode = @'
using System;
using System.Collections.Concurrent;
using System.Diagnostics;
using System.Net;
using System.Net.Http;
using System.Text;
using System.Threading;
using System.Threading.Tasks;

public class FlashSaleStressResult
{
    public int TotalRequests;
    public int SuccessCount;
    public int SoldOutCount;
    public int RateLimitedCount;
    public int DuplicateCount;
    public int HttpErrorCount;
    public int ExceptionCount;
    public long TotalElapsedMs;
    public double ThroughputRps;
    public double AvgLatencyMs;
    public long P50LatencyMs;
    public long P95LatencyMs;
    public long P99LatencyMs;
    public long MaxLatencyMs;
    public string SampleError;
}

public static class FlashSaleStressDriver
{
    public static FlashSaleStressResult Run(
        string endpoint,
        string productId,
        int totalUsers,
        int maxConcurrency,
        string successKeyword,
        string soldOutKeyword,
        string duplicateKeyword)
    {
        ServicePointManager.DefaultConnectionLimit = Math.Max(maxConcurrency * 2, 512);
        ServicePointManager.FindServicePoint(new Uri(endpoint)).ConnectionLimit = Math.Max(maxConcurrency * 2, 512);
        ServicePointManager.Expect100Continue = false;

        var handler = new HttpClientHandler();
        using (var client = new HttpClient(handler))
        {
            client.Timeout = TimeSpan.FromSeconds(30);

            int success = 0;
            int soldOut = 0;
            int rateLimited = 0;
            int duplicate = 0;
            int httpError = 0;
            int exceptions = 0;
            string sampleError = "";

            long[] latencies = new long[totalUsers];
            var semaphore = new SemaphoreSlim(maxConcurrency, maxConcurrency);
            var tasks = new Task[totalUsers];

            var totalSw = Stopwatch.StartNew();

            for (int i = 0; i < totalUsers; i++)
            {
                int idx = i;
                tasks[i] = Task.Run(async () =>
                {
                    await semaphore.WaitAsync().ConfigureAwait(false);
                    try
                    {
                        string userId = "USER-10K-" + productId + "-" + idx;
                        string json = "{\"userId\":\"" + userId + "\",\"productId\":\"" + productId + "\"}";
                        var content = new StringContent(json, Encoding.UTF8, "application/json");

                        var reqSw = Stopwatch.StartNew();
                        using (var resp = await client.PostAsync(endpoint, content).ConfigureAwait(false))
                        {
                            string body = await resp.Content.ReadAsStringAsync().ConfigureAwait(false);
                            reqSw.Stop();
                            latencies[idx] = reqSw.ElapsedMilliseconds;

                            int status = (int)resp.StatusCode;
                            if (status == 200)
                            {
                                if (body.Contains(successKeyword))
                                    Interlocked.Increment(ref success);
                                else if (body.Contains(soldOutKeyword))
                                    Interlocked.Increment(ref soldOut);
                                else if (body.Contains(duplicateKeyword))
                                    Interlocked.Increment(ref duplicate);
                                else
                                {
                                    Interlocked.Increment(ref httpError);
                                    if (string.IsNullOrEmpty(sampleError))
                                        sampleError = "HTTP 200 Unexpected: " + body;
                                }
                            }
                            else if (status == 429)
                            {
                                Interlocked.Increment(ref rateLimited);
                            }
                            else
                            {
                                Interlocked.Increment(ref httpError);
                                if (string.IsNullOrEmpty(sampleError))
                                    sampleError = "HTTP " + status + ": " + body;
                            }
                        }
                    }
                    catch (Exception ex)
                    {
                        Interlocked.Increment(ref exceptions);
                        if (string.IsNullOrEmpty(sampleError))
                            sampleError = ex.GetType().Name + ": " + ex.Message;
                    }
                    finally
                    {
                        semaphore.Release();
                    }
                });
            }

            Task.WaitAll(tasks);
            totalSw.Stop();

            Array.Sort(latencies);
            long sum = 0;
            for (int i = 0; i < totalUsers; i++) sum += latencies[i];

            long elapsedMs = Math.Max(1L, totalSw.ElapsedMilliseconds);
            return new FlashSaleStressResult
            {
                TotalRequests = totalUsers,
                SuccessCount = success,
                SoldOutCount = soldOut,
                RateLimitedCount = rateLimited,
                DuplicateCount = duplicate,
                HttpErrorCount = httpError,
                ExceptionCount = exceptions,
                TotalElapsedMs = elapsedMs,
                ThroughputRps = (totalUsers * 1000.0) / elapsedMs,
                AvgLatencyMs = (double)sum / totalUsers,
                P50LatencyMs = latencies[(int)(totalUsers * 0.50)],
                P95LatencyMs = latencies[(int)(totalUsers * 0.95)],
                P99LatencyMs = latencies[(int)(totalUsers * 0.99)],
                MaxLatencyMs = latencies[totalUsers - 1],
                SampleError = sampleError
            };
        }
    }
}
'@

if (-not ("FlashSaleStressDriver" -as [type])) {
    Add-Type -TypeDefinition $csharpCode -ReferencedAssemblies @("System.Net.Http")
}

# 在建立任何連線前提高 .NET Framework 4.8 每個 Host 的最大連線數上限 (預設僅為 2)
[System.Net.ServicePointManager]::DefaultConnectionLimit = [Math]::Max($MaxConcurrency * 2, 512)
[System.Net.ServicePointManager]::Expect100Continue = $false

$base = $BaseUrl.TrimEnd('/')
$productsUrl = "$base/api/v1/products"
$purchaseUrl = "$base/api/v1/flash-sales/purchase"
$runId = (Get-Date -Format "yyyyMMddHHmmss")
$productId = "PROD-10K-$runId"

Write-Host "============================================================" -ForegroundColor Cyan
Write-Host " 電商秒殺壓測：$TotalUsers 人搶 $Stock 件 (併發度=$MaxConcurrency)" -ForegroundColor Cyan
Write-Host " Target: $purchaseUrl" -ForegroundColor Cyan
Write-Host "============================================================" -ForegroundColor Cyan

# 1. 建立壓測商品（同時自動預熱 Redis 庫存）
$http = New-Object System.Net.Http.HttpClient
try {
    $createBody = @{
        productId    = $productId
        name         = "萬人秒殺限定商品"
        description  = "$TotalUsers 搶 $Stock 壓力測試"
        price        = 19990.00
        initialStock = $Stock
    } | ConvertTo-Json -Compress

    $createContent = New-Object System.Net.Http.StringContent($createBody, [System.Text.Encoding]::UTF8, "application/json")
    $createResp = $http.PostAsync($productsUrl, $createContent).GetAwaiter().GetResult()
    if ([int]$createResp.StatusCode -ne 201) {
        $errBody = $createResp.Content.ReadAsStringAsync().GetAwaiter().GetResult()
        throw "建立壓測商品失敗: HTTP $([int]$createResp.StatusCode) $errBody"
    }

    # 預熱靜態商品詳情快取
    $warmResp = $http.GetAsync("$productsUrl/$productId").GetAwaiter().GetResult()
    if ([int]$warmResp.StatusCode -ne 200) {
        throw "預熱靜態商品快取失敗: HTTP $([int]$warmResp.StatusCode)"
    }
    Write-Host "[INIT] 商品 [$productId] 建立並預熱完成 (initialStock=$Stock)" -ForegroundColor Yellow

    # 2. 執行萬人搶購壓測
    Write-Host "[RUN ] 開始發射 $TotalUsers 筆併發請求..." -ForegroundColor Yellow
    $result = [FlashSaleStressDriver]::Run(
        $purchaseUrl,
        $productId,
        $TotalUsers,
        $MaxConcurrency,
        "搶購成功",
        "已售完",
        "無法重複購買"
    )

    # 3. 驗證壓測後動靜分離商品詳情 (使用全新 HttpClient 避免壓測期間閒置連線遭伺服器關閉)
    $verifyHttp = New-Object System.Net.Http.HttpClient
    try {
        $afterResp = $verifyHttp.GetAsync("$productsUrl/$productId").GetAwaiter().GetResult()
        $afterBody = $afterResp.Content.ReadAsStringAsync().GetAwaiter().GetResult()
        $afterJson = $afterBody | ConvertFrom-Json
    }
    finally {
        $verifyHttp.Dispose()
    }

    Write-Host ""
    Write-Host "============================================================" -ForegroundColor Cyan
    Write-Host " 壓測結果報告 ($productId)" -ForegroundColor Cyan
    Write-Host "============================================================" -ForegroundColor Cyan
    Write-Host ("Total Requests  : {0}" -f $result.TotalRequests)
    Write-Host ("Success (200)   : {0}  (Expected: {1})" -f $result.SuccessCount, $Stock)
    Write-Host ("Sold Out (200)  : {0}  (Expected: {1})" -f $result.SoldOutCount, ($TotalUsers - $Stock))
    Write-Host ("RateLimit (429) : {0}" -f $result.RateLimitedCount)
    Write-Host ("Duplicate (200) : {0}" -f $result.DuplicateCount)
    Write-Host ("HTTP Errors     : {0}" -f $result.HttpErrorCount)
    Write-Host ("Exceptions      : {0}" -f $result.ExceptionCount)
    if ($result.SampleError) {
        Write-Host ("Sample Error    : {0}" -f $result.SampleError) -ForegroundColor Red
    }
    Write-Host ("Total Elapsed   : {0} ms" -f $result.TotalElapsedMs)
    Write-Host ("Throughput      : {0:N1} req/s" -f $result.ThroughputRps) -ForegroundColor Green
    Write-Host ("Latency (ms)    : Avg={0:N1}, P50={1}, P95={2}, P99={3}, Max={4}" -f $result.AvgLatencyMs, $result.P50LatencyMs, $result.P95LatencyMs, $result.P99LatencyMs, $result.MaxLatencyMs)
    Write-Host ("After Detail    : availableStock={0}, soldOut={1}" -f $afterJson.availableStock, $afterJson.soldOut)
    Write-Host "============================================================" -ForegroundColor Cyan

    $passed = ($result.SuccessCount -eq $Stock) `
        -and ($result.SoldOutCount -eq ($TotalUsers - $Stock)) `
        -and ($result.HttpErrorCount -eq 0) `
        -and ($result.ExceptionCount -eq 0) `
        -and ($afterJson.availableStock -eq 0) `
        -and ($afterJson.soldOut -eq $true)

    if ($passed) {
        Write-Host "[PASS] $TotalUsers 搶 $Stock 精準防超賣驗證通過！" -ForegroundColor Green
    } else {
        Write-Host "[FAIL] 壓測斷言未通過，請檢查上方數據！" -ForegroundColor Red
    }

    Write-Host ""
    Write-Host "MySQL 非同步落庫驗證 SQL (等待 2~3 秒後執行，預期 COUNT = $Stock)：" -ForegroundColor Cyan
    Write-Host "  SELECT COUNT(*) FROM redis_flash_sale.flash_sale_orders WHERE product_id = '$productId';" -ForegroundColor DarkGray

    if (-not $passed) {
        exit 1
    }
}
finally {
    $http.Dispose()
}
