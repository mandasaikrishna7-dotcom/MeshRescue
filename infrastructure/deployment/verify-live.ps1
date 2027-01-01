<#
.SYNOPSIS
Verifies a live PostgreSQL-backed MeshRescue backend instance without printing passwords or JWTs.
#>
param(
  [string]$BaseUrl = "http://localhost:8080",
  [string]$AdminEmail = $env:MESHRESCUE_BOOTSTRAP_ADMIN_EMAIL,
  [string]$AdminPassword = $env:MESHRESCUE_BOOTSTRAP_ADMIN_PASSWORD
)

$ErrorActionPreference = "Stop"

function Invoke-ApiJson {
  param(
    [string]$Method,
    [string]$Path,
    [hashtable]$Headers = @{},
    [object]$Body = $null
  )
  $uri = "$($BaseUrl.TrimEnd('/'))$Path"
  $params = @{
    Method = $Method
    Uri = $uri
    Headers = $Headers
    UseBasicParsing = $true
  }
  if ($null -ne $Body) {
    $params.ContentType = "application/json"
    $params.Body = ($Body | ConvertTo-Json -Depth 5)
  }
  try {
    $resp = Invoke-WebRequest @params
    $rawText =
      if ($resp.Content -is [byte[]]) {
        [System.Text.Encoding]::UTF8.GetString($resp.Content)
      } else {
        [string]$resp.Content
      }
    $json = if ($rawText) { $rawText | ConvertFrom-Json } else { $null }
    return @{ StatusCode = [int]$resp.StatusCode; Body = $json }
  } catch [System.Net.WebException] {
    $webResp = $_.Exception.Response
    if ($null -eq $webResp) { throw }
    $reader = New-Object System.IO.StreamReader($webResp.GetResponseStream())
    $raw = $reader.ReadToEnd()
    $json = if ($raw) { try { $raw | ConvertFrom-Json } catch { $null } } else { $null }
    return @{ StatusCode = [int]$webResp.StatusCode; Body = $json }
  }
}

Write-Host "1. Checking GET /api/v1/health..."
$health = Invoke-ApiJson -Method "GET" -Path "/api/v1/health"
if ($health.StatusCode -ne 200 -or $health.Body.database -ne "UP") {
  throw "Health check failed: HTTP $($health.StatusCode), database=$($health.Body.database)"
}
Write-Host "   OK: status=$($health.Body.status), database=$($health.Body.database)"

Write-Host "2. Checking GET /actuator/health..."
$act = Invoke-ApiJson -Method "GET" -Path "/actuator/health"
if ($act.StatusCode -ne 200 -or $act.Body.status -ne "UP") {
  throw "Actuator health failed: HTTP $($act.StatusCode)"
}
Write-Host "   OK: actuator=$($act.Body.status)"

Write-Host "3. Verifying unauthenticated /api/v1/emergencies returns 401..."
$unauth = Invoke-ApiJson -Method "GET" -Path "/api/v1/emergencies"
if ($unauth.StatusCode -ne 401) {
  throw "Expected 401 for unauthenticated request, got $($unauth.StatusCode)"
}
Write-Host "   OK: rejected with 401"

if ([string]::IsNullOrWhiteSpace($AdminEmail) -or [string]::IsNullOrWhiteSpace($AdminPassword)) {
  throw "Set AdminEmail/AdminPassword parameters or MESHRESCUE_BOOTSTRAP_ADMIN_EMAIL / MESHRESCUE_BOOTSTRAP_ADMIN_PASSWORD."
}

Write-Host "4. Verifying invalid credentials return 401..."
$badLogin = Invoke-ApiJson -Method "POST" -Path "/api/v1/auth/login" -Body @{
  email = $AdminEmail
  password = "InvalidPassword!000"
}
if ($badLogin.StatusCode -ne 401) {
  throw "Expected 401 for bad password, got $($badLogin.StatusCode)"
}
Write-Host "   OK: rejected with 401"

Write-Host "5. Logging in as provisioned ADMIN..."
$adminLogin = Invoke-ApiJson -Method "POST" -Path "/api/v1/auth/login" -Body @{
  email = $AdminEmail
  password = $AdminPassword
}
if ($adminLogin.StatusCode -ne 200 -or -not $adminLogin.Body.accessToken) {
  throw "Admin login failed with HTTP $($adminLogin.StatusCode)"
}
$adminHeaders = @{ Authorization = "Bearer $($adminLogin.Body.accessToken)" }
Write-Host "   OK: signed in with role=$($adminLogin.Body.role)"

Write-Host "6. Verifying GET /api/v1/auth/me..."
$me = Invoke-ApiJson -Method "GET" -Path "/api/v1/auth/me" -Headers $adminHeaders
if ($me.StatusCode -ne 200 -or $me.Body.role -ne "ADMIN") {
  throw "/api/v1/auth/me check failed: HTTP $($me.StatusCode)"
}
Write-Host "   OK: principal verified (role=$($me.Body.role))"

Write-Host "7. Verifying GET /api/v1/emergencies..."
$emergencies = Invoke-ApiJson -Method "GET" -Path "/api/v1/emergencies" -Headers $adminHeaders
if ($emergencies.StatusCode -ne 200) {
  throw "GET /api/v1/emergencies failed: HTTP $($emergencies.StatusCode)"
}
Write-Host "   OK: totalElements=$($emergencies.Body.totalElements)"

$suffix = [Guid]::NewGuid().ToString("N").Substring(0, 8)
$tempVolunteerEmail = "verify-volunteer-$suffix@meshrescue.local"
$tempCitizenEmail = "verify-citizen-$suffix@meshrescue.local"
$tempPass = "VerifyPass!$suffix"

Write-Host "8. Verifying ADMIN POST /api/v1/auth/users provisioning..."
$createdVol = Invoke-ApiJson -Method "POST" -Path "/api/v1/auth/users" -Headers $adminHeaders -Body @{
  email = $tempVolunteerEmail
  password = $tempPass
  role = "VOLUNTEER"
}
if ($createdVol.StatusCode -ne 201 -or $createdVol.Body.role -ne "VOLUNTEER") {
  throw "Admin user provisioning failed: HTTP $($createdVol.StatusCode)"
}
Write-Host "   OK: provisioned VOLUNTEER id=$($createdVol.Body.userId)"

Write-Host "9. Registering temporary CITIZEN and verifying admin restriction (403)..."
$regCit = Invoke-ApiJson -Method "POST" -Path "/api/v1/auth/register" -Body @{
  email = $tempCitizenEmail
  password = $tempPass
}
if ($regCit.StatusCode -ne 201 -or $regCit.Body.role -ne "CITIZEN") {
  throw "Citizen registration failed: HTTP $($regCit.StatusCode)"
}
$citHeaders = @{ Authorization = "Bearer $($regCit.Body.accessToken)" }

$citEmerg = Invoke-ApiJson -Method "GET" -Path "/api/v1/emergencies" -Headers $citHeaders
$citAdmin = Invoke-ApiJson -Method "POST" -Path "/api/v1/auth/users" -Headers $citHeaders -Body @{
  email = "blocked-$suffix@meshrescue.local"
  password = $tempPass
  role = "ADMIN"
}
if ($citEmerg.StatusCode -ne 403 -or $citAdmin.StatusCode -ne 403) {
  throw "Expected 403 for citizen access; got emergencies=$($citEmerg.StatusCode), users=$($citAdmin.StatusCode)"
}
Write-Host "   OK: citizen restricted with 403 on emergency queries and user provisioning"

Write-Host "10. Live verification passed. Restart backend and re-run login with $tempVolunteerEmail to confirm persistence."
