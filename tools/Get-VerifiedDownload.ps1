# Get-VerifiedDownload.ps1 —— 带强制校验的下载闸门
# 用法:
#   Get-VerifiedDownload.ps1 -Url <下载地址> -Sha256 <官方sha256> -Out <本地路径>
# 规则: checksum 必须来自官方清单（api.github.com / vendor API），镜像源只当传输通道。
#       哈希不匹配 → 立即删除本地文件并抛错，绝不放行。
param(
    [Parameter(Mandatory)] [string]$Url,
    [Parameter(Mandatory)] [string]$Sha256,
    [Parameter(Mandatory)] [string]$Out
)
$ErrorActionPreference = 'Stop'

# 已存在且校验通过则直接复用
if (Test-Path $Out) {
    $exist = (Get-FileHash $Out -Algorithm SHA256).Hash.ToLower()
    if ($exist -eq $Sha256.ToLower()) { "SKIP: 已存在且校验通过 -> $Out"; exit 0 }
}

"下载: $Url"
$proxy = $env:DL_PROXY  # 可选: ghfast 等代理前缀, 例: https://ghfast.top/
$realUrl = if ($proxy) { "$proxy$Url" } else { $Url }
$attempted = $false
foreach ($u in @($realUrl, $Url) | Select-Object -Unique) {
    curl.exe -sL --connect-timeout 20 -o $Out $u
    $attempted = $true
    if ((Test-Path $Out) -and ((Get-Item $Out).Length -gt 0)) { break }
}
if (-not $attempted -or -not (Test-Path $Out)) { throw "下载失败" }

$actual = (Get-FileHash $Out -Algorithm SHA256).Hash.ToLower()
$expect = $Sha256.ToLower()
"本地: $actual"
"官方: $expect"
if ($actual -ne $expect) {
    Remove-Item -LiteralPath $Out -Force
    throw "校验失败！已删除不匹配文件。检查: 1)sha256是否来自官方且对应同一版本/标签 2)下载通道是否被篡改"
}
"OK: 校验通过 -> $Out"
