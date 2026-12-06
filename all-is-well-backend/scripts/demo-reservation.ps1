param(
    [ValidateRange(1, 65535)]
    [int]$Port = 4000
)

$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.Net.Http
$base = "http://127.0.0.1:$Port/api/reservations"
$queue = Invoke-RestMethod -Method Post -Uri "$base/queue" -TimeoutSec 8
$headers = @{ 'X-Queue-Token' = $queue.token }
try {
    $admission = Invoke-RestMethod -Uri "$base/queue" -Headers $headers -TimeoutSec 8
    if ($admission.state -ine 'ADMITTED') {
        throw "The demo session is waiting at position $($admission.position). Run again when an admission slot is available."
    }

    $flight = "GMP-CJU-DEMO-$([guid]::NewGuid().ToString('N').Substring(0, 8))"
    $body = @{ flightKey = $flight; seats = @('13A') } | ConvertTo-Json -Compress
    $hold = Invoke-RestMethod -Method Post -Uri "$base/holds" -Headers $headers `
        -Body $body -ContentType 'application/json' -TimeoutSec 8
    $client = [System.Net.Http.HttpClient]::new()
    try {
        $client.Timeout = [TimeSpan]::FromSeconds(8)
        $client.DefaultRequestHeaders.Add('X-Queue-Token', $queue.token)
        $response = $client.PostAsync("$base/holds/$($hold.holdId)/confirm", $null).GetAwaiter().GetResult()
        try {
            $bodyText = $response.Content.ReadAsStringAsync().GetAwaiter().GetResult()
            if ([int]$response.StatusCode -ne 403 -or ($bodyText | ConvertFrom-Json).code -ne 'PAYMENT_REQUIRED') {
                throw 'Expected HTTP 403 PAYMENT_REQUIRED without an INICIS approval.'
            }
        } finally {
            $response.Dispose()
        }
    } finally {
        $client.Dispose()
    }

    [pscustomobject]@{
        Admission = $admission.state
        Flight = $flight
        Seat = '13A'
        DirectConfirmation = 'PAYMENT_REQUIRED'
    }
} finally {
    Invoke-RestMethod -Method Delete -Uri "$base/queue" -Headers $headers -TimeoutSec 8 | Out-Null
}
