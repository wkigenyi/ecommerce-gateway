# Checks MTN MoMo Disbursements sandbox keys with the same calls the gateway makes for a payout.
# Sandbox only: no real money moves. Run it in your own PowerShell window; it asks for the keys.
param(
    [string]$SubscriptionKey,
    [string]$ApiUser,
    [string]$ApiKey,
    [string]$CallbackHost = 'paymicropay.fiizi.io'
)

[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
$base = 'https://sandbox.momodeveloper.mtn.com'

function Invoke-Mtn($Method, $Path, $Headers, $Body) {
    $p = @{ Uri = "$base$Path"; Method = $Method; Headers = $Headers; UseBasicParsing = $true; TimeoutSec = 30 }
    if ($Body) { $p.Body = $Body; $p.ContentType = 'application/json' }
    elseif ($Method -eq 'POST') { $p.Body = '' }
    try {
        $r = Invoke-WebRequest @p
        return [pscustomobject]@{ Status = [int]$r.StatusCode; Body = [string]$r.Content }
    } catch {
        $resp = $_.Exception.Response
        if ($null -eq $resp) { return [pscustomobject]@{ Status = 0; Body = $_.Exception.Message } }
        $text = $_.ErrorDetails.Message
        if (-not $text) {
            $reader = New-Object IO.StreamReader($resp.GetResponseStream())
            $text = $reader.ReadToEnd()
        }
        return [pscustomobject]@{ Status = [int]$resp.StatusCode; Body = $text }
    }
}

function Stop-Check($Step, $R) {
    Write-Host "FAILED at: $Step (HTTP $($R.Status))" -ForegroundColor Red
    Write-Host $R.Body
    exit 1
}

if (-not $SubscriptionKey) { $SubscriptionKey = (Read-Host 'Disbursements subscription key (primary)').Trim() }
if (-not $ApiUser) { $ApiUser = (Read-Host 'API user (leave empty to create one)').Trim() }
if ($ApiUser -and -not $ApiKey) { $ApiKey = (Read-Host 'API key').Trim() }
$sub = @{ 'Ocp-Apim-Subscription-Key' = $SubscriptionKey }

if (-not $ApiUser) {
    $ApiUser = [guid]::NewGuid().ToString()
    $r = Invoke-Mtn POST '/v1_0/apiuser' ($sub + @{ 'X-Reference-Id' = $ApiUser }) "{`"providerCallbackHost`":`"$CallbackHost`"}"
    if ($r.Status -ne 201) { Stop-Check 'create API user' $r }
    $r = Invoke-Mtn POST "/v1_0/apiuser/$ApiUser/apikey" $sub $null
    if ($r.Status -ne 201) { Stop-Check 'create API key' $r }
    $ApiKey = ($r.Body | ConvertFrom-Json).apiKey
    Write-Host 'Created an API user. Keep these for the server (do not paste the key into a chat):' -ForegroundColor Yellow
    Write-Host "  MTN_DISBURSEMENT_API_USER=$ApiUser"
    Write-Host "  MTN_DISBURSEMENT_API_KEY=$ApiKey"
}

$basic = [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes("${ApiUser}:${ApiKey}"))
$r = Invoke-Mtn POST '/disbursement/token/' ($sub + @{ Authorization = "Basic $basic" }) $null
if ($r.Status -ne 200) { Stop-Check 'get token' $r }
$token = ($r.Body | ConvertFrom-Json).access_token
Write-Host 'Token: OK' -ForegroundColor Green
$auth = $sub + @{ Authorization = "Bearer $token"; 'X-Target-Environment' = 'sandbox' }

$r = Invoke-Mtn GET '/disbursement/v1_0/account/balance' $auth $null
Write-Host "Balance: HTTP $($r.Status) $($r.Body)"

# A Ugandan number as the gateway would send, then MTN's documented test number for a failure.
$bad = $false
foreach ($t in @(@{ To = '256772123456'; Expect = 'SUCCESSFUL' }, @{ To = '46733123450'; Expect = 'FAILED' })) {
    $ref = [guid]::NewGuid().ToString()
    $body = @{
        amount = '1000'; currency = 'EUR'; externalId = [guid]::NewGuid().ToString()
        payee = @{ partyIdType = 'MSISDN'; partyId = $t.To }
        payerMessage = 'SB 20261231 01 TEST'; payeeNote = 'SB 20261231 01 TEST'
    } | ConvertTo-Json -Compress
    $r = Invoke-Mtn POST '/disbursement/v1_0/transfer' ($auth + @{ 'X-Reference-Id' = $ref }) $body
    Write-Host "Transfer to $($t.To): HTTP $($r.Status) $($r.Body)"
    if ($r.Status -ne 202) { $bad = $true; continue }
    $state = $null
    for ($i = 0; $i -lt 6; $i++) {
        Start-Sleep -Seconds 3
        $s = Invoke-Mtn GET "/disbursement/v1_0/transfer/$ref" $auth $null
        if ($s.Status -eq 200) { $state = ($s.Body | ConvertFrom-Json).status }
        if ($state -and $state -ne 'PENDING') { break }
    }
    Write-Host "  Status: HTTP $($s.Status) $($s.Body)"
    if ($state -eq $t.Expect) { Write-Host "  As expected: $state" -ForegroundColor Green }
    else { $bad = $true; Write-Host "  Expected $($t.Expect), got $state" -ForegroundColor Yellow }
}
if ($bad) { Write-Host 'Something differed: copy the Transfer and Status lines (they hold no keys).' -ForegroundColor Yellow; exit 1 }
Write-Host 'All good: the disbursement keys work.' -ForegroundColor Green
