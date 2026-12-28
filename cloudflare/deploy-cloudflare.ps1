# Deploys Paries v4.2 Cloudflare Worker Relay safely using encrypted secrets (ZERO keys stored in Git).
# Usage: .\deploy-cloudflare.ps1
$ErrorActionPreference = "Stop"
Set-Location $PSScriptRoot

Write-Host "=== Paries v4.2 Cloudflare Relay Deployer ===" -ForegroundColor Cyan
if (-not (Get-Command npx -ErrorAction SilentlyContinue)) { throw "Node.js / npx not found." }

Write-Host "1) Checking Cloudflare auth..." -ForegroundColor Yellow
npx --yes wrangler whoami
if ($LASTEXITCODE -ne 0) {
  Write-Host "Please login in browser..." -ForegroundColor Yellow
  npx --yes wrangler login
}

Write-Host "2) Deploying worker paries-relay..." -ForegroundColor Yellow
npx --yes wrangler deploy

function Put-Secret([string]$Name, [string]$Prompt, [string]$DefaultValue = "") {
  $val = $DefaultValue
  if ([string]::IsNullOrWhiteSpace($val)) {
    $sec = Read-Host $Prompt -AsSecureString
    $ptr = [System.Runtime.InteropServices.Marshal]::SecureStringToBSTR($sec)
    $val = [System.Runtime.InteropServices.Marshal]::PtrToStringAuto($ptr)
    [System.Runtime.InteropServices.Marshal]::ZeroFreeBSTR($ptr)
  }
  if (-not [string]::IsNullOrWhiteSpace($val)) {
    $val | npx --yes wrangler secret put $Name
    Write-Host "  ✓ Secret $Name uploaded." -ForegroundColor Green
  }
}

$tokBytes = New-Object byte[] 24
[System.Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($tokBytes)
$autoTok = ([Convert]::ToBase64String($tokBytes)).Replace("+","-").Replace("/","_").TrimEnd("=")

Write-Host "3) Uploading encrypted secrets (leave blank to skip optional keys)..." -ForegroundColor Yellow
Put-Secret "RELAY_TOKEN" "Press Enter to use generated RELAY_TOKEN" $autoTok
Put-Secret "GEMINI_KEY_1" "GEMINI_KEY_1 (primary)"
Put-Secret "GEMINI_KEY_2" "GEMINI_KEY_2 (backup, optional)"
Put-Secret "GEMINI_KEY_3" "GEMINI_KEY_3 (backup, optional)"
Put-Secret "OPENAI_API_KEY" "OPENAI_API_KEY (optional)"

Set-Clipboard -Value $autoTok
Write-Host "`nDONE! RELAY_TOKEN copied to clipboard (NOT printed). Paste your workers.dev URL + RELAY_TOKEN into Paries Settings -> Cloudflare Relay." -ForegroundColor Green
