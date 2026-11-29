# Copyright (c) 2026 The PQCH developers
# Distributed under the MIT software license, see the accompanying
# file COPYING or http://www.opensource.org/licenses/mit-license.php.
#
# PQCH no Windows: arranca o minerador do pool (pqch-pool.exe --pqch-miner) e responde ao painel com o estado
# deste PC em http://localhost:8099/estado.json (só neste PC: não precisa de administrador nem de mexer na
# firewall). Mostra o registo do minerador na janela, como antes. Ctrl+C para os dois.
#
#   .\minerar-com-painel.ps1 -Morada pqc1p... [-Threads 8] [-Pasta <pasta do pqch-pool.exe>]
#                            [-Pool 187.127.89.83:29341] [-Porta 8099] [-SemFast]
#
# Se o minerador parar sozinho, volta a arrancá-lo ao fim de 10 s. Funciona no Windows PowerShell 5.1.
param(
    [Parameter(Mandatory = $true)][string]$Morada,
    [int]$Threads = 8,
    [string]$Pasta = "",
    [string]$Pool = "187.127.89.83:29341",
    [int]$Porta = 8099,
    [switch]$SemFast
)
$ErrorActionPreference = "Stop"
# No Windows PowerShell 5.1, $PSScriptRoot ainda está vazio nos valores por omissão do param(): resolver aqui.
if (-not $Pasta) { $Pasta = Split-Path -Parent $MyInvocation.MyCommand.Path }
if (-not $Pasta) { $Pasta = (Get-Location).Path }

if ($Morada -notmatch '^pqc(rt|t)?1p[0-9a-z]{50,}$') { throw "A morada tem de começar por pqc1p (a tua morada de recompensas)." }
$exe = Join-Path $Pasta "pqch-pool.exe"
if (-not (Test-Path $exe)) { $exe = Join-Path $Pasta "pqch-pool" }   # (testes fora do Windows)
if (-not (Test-Path $exe)) { throw "Não encontro o pqch-pool.exe em $Pasta (usa -Pasta)." }

# Estado partilhado entre o leitor do registo e o servidor HTTP
$E = [hashtable]::Synchronized(@{
    hashrate = $null; hashrate_t = $null; threads = $Threads; dataset = $null; scratch = $null
    partilhas = New-Object System.Collections.ArrayList; inicio = Get-Date; estado = "activating"
})

function Info-Sistema {
    $r = @{ nome = $env:COMPUTERNAME; processador = ""; threads_logicas = [Environment]::ProcessorCount
            temperatura_c = $null; carga = @(0, 0, 0); ligado_ha_s = 0; memoria_gb = 0; memoria_livre_gb = 0
            paginas_grandes = @{ total = 0; livres = 0 }; disco_livre_pct = $null }
    try {
        $cpu = Get-CimInstance Win32_Processor | Select-Object -First 1
        $os = Get-CimInstance Win32_OperatingSystem
        $r.processador = $cpu.Name.Trim()
        $l = [math]::Round($cpu.LoadPercentage / 100.0 * $r.threads_logicas, 1)
        $r.carga = @($l, $l, $l)
        $r.ligado_ha_s = [int]((Get-Date) - $os.LastBootUpTime).TotalSeconds
        $r.memoria_gb = [math]::Round($os.TotalVisibleMemorySize / 1MB, 1)
        $r.memoria_livre_gb = [math]::Round($os.FreePhysicalMemory / 1MB, 1)
        $d = Get-CimInstance Win32_LogicalDisk -Filter "DeviceID='$($env:SystemDrive)'"
        if ($d.Size) { $r.disco_livre_pct = [math]::Round(100.0 * $d.FreeSpace / $d.Size, 1) }
    } catch { }
    return $r
}

function Estado-Json {
    $agora = Get-Date
    $ha = $null; if ($E.hashrate_t) { $ha = [int]($agora - $E.hashrate_t).TotalSeconds }
    $ultima = $null; $n1h = 0
    foreach ($t in @($E.partilhas)) { if (($agora - $t).TotalSeconds -le 3600) { $n1h++ } }
    if ($E.partilhas.Count) { $ultima = [int]($agora - $E.partilhas[$E.partilhas.Count - 1]).TotalSeconds }
    $o = @{
        hora = [DateTimeOffset]::UtcNow.ToUnixTimeSeconds()
        sistema = (Info-Sistema)
        mineracao = @{ servico = "pqch-pool.exe"; estado = $E.estado; hashrate = $E.hashrate; hashrate_ha_s = $ha
                       threads = $E.threads; paginas_grandes_dataset = $E.dataset; paginas_grandes_threads = $E.scratch
                       sincronizado = $null; ultima_partilha_ha_s = $ultima; partilhas_1h = $n1h }
        no = $null; explorador = $null
    }
    return ($o | ConvertTo-Json -Depth 5 -Compress)
}

function Ler-Linha([string]$linha) {
    if ($null -eq $linha) { return }
    $l = $linha -replace ([string][char]27 + '\[[0-9;]*m'), ""   # cores do registo
    Write-Host $l
    if ($l -match 'hashrate (\d+) H/s') {
        $E.hashrate = [int]$Matches[1]; $E.hashrate_t = Get-Date
        if ($l -match 'large pages: dataset (yes|no)') { $E.dataset = ($Matches[1] -eq "yes") }
        if ($l -match 'scratchpads (\d+/\d+)') { $E.scratch = $Matches[1] }
    }
    if ($l -match 'PQCH miner: (\d+) thread') { $E.threads = [int]$Matches[1] }
    if ($l -match 'share accepted by the pool') {
        [void]$E.partilhas.Add((Get-Date))
        while ($E.partilhas.Count -gt 500) { $E.partilhas.RemoveAt(0) }
    }
}

function Arrancar-Minerador {
    $a = @("--pqch-miner", $Pool, $Morada, "--threads", "$Threads")
    if (-not $SemFast) { $a += "--fast" }
    $psi = New-Object System.Diagnostics.ProcessStartInfo
    $psi.FileName = $exe
    $psi.Arguments = ($a -join " ")
    $psi.WorkingDirectory = (Split-Path $exe)
    $psi.UseShellExecute = $false
    $psi.RedirectStandardOutput = $true
    $psi.RedirectStandardError = $true
    $p = [System.Diagnostics.Process]::Start($psi)
    $E.estado = "active"
    Write-Host "== minerador arrancado (PID $($p.Id)): $($psi.Arguments)"
    return $p
}

# Servidor só em localhost: http://localhost:8099/estado.json
$http = New-Object System.Net.HttpListener
$http.Prefixes.Add("http://localhost:$Porta/")
$http.Prefixes.Add("http://127.0.0.1:$Porta/")
$http.Start()
Write-Host "== painel: estado deste PC em http://localhost:$Porta/estado.json (só neste PC)"

$proc = $null; $out = $null; $err = $null; $pedido = $null; $reinicio = $null
try {
    while ($true) {
        # minerador: arrancar, ler linhas, voltar a arrancar se parar
        if ($null -eq $proc -or $proc.HasExited) {
            if ($proc -and $proc.HasExited -and -not $reinicio) {
                $E.estado = "failed"; $E.hashrate = $null
                Write-Host "== o minerador parou (código $($proc.ExitCode)); volto a arrancar em 10 s"
                $reinicio = (Get-Date).AddSeconds(10)
            }
            if (-not $proc -or ($reinicio -and (Get-Date) -ge $reinicio)) {
                $proc = Arrancar-Minerador; $reinicio = $null
                $out = $proc.StandardOutput.ReadLineAsync(); $err = $proc.StandardError.ReadLineAsync()
            }
        }
        if ($out -and $out.IsCompleted) { Ler-Linha $out.Result; if ($null -ne $out.Result) { $out = $proc.StandardOutput.ReadLineAsync() } else { $out = $null } }
        if ($err -and $err.IsCompleted) { Ler-Linha $err.Result; if ($null -ne $err.Result) { $err = $proc.StandardError.ReadLineAsync() } else { $err = $null } }

        # painel: responder a um pedido (GET /estado.json; OPTIONS para o navegador)
        if ($null -eq $pedido) { $pedido = $http.GetContextAsync() }
        if ($pedido.IsCompleted) {
            $ctx = $pedido.Result; $pedido = $null
            $res = $ctx.Response
            $res.Headers.Add("Access-Control-Allow-Origin", "*")
            $res.Headers.Add("Access-Control-Allow-Private-Network", "true")
            $res.Headers.Add("Cache-Control", "no-store")
            $codigo = 404; $corpo = '{"erro":"não existe"}'
            if ($ctx.Request.HttpMethod -eq "OPTIONS") { $codigo = 204; $corpo = "" }
            elseif ($ctx.Request.HttpMethod -eq "GET" -and $ctx.Request.Url.AbsolutePath -eq "/estado.json") { $codigo = 200; $corpo = Estado-Json }
            $b = [Text.Encoding]::UTF8.GetBytes($corpo)
            $res.StatusCode = $codigo
            $res.ContentType = "application/json; charset=utf-8"
            $res.ContentLength64 = $b.Length
            if ($b.Length) { $res.OutputStream.Write($b, 0, $b.Length) }
            $res.Close()
            continue
        }
        if (-not (($out -and $out.IsCompleted) -or ($err -and $err.IsCompleted))) { Start-Sleep -Milliseconds 100 }
    }
} finally {
    Write-Host "== a parar"
    if ($proc -and -not $proc.HasExited) { try { $proc.Kill() } catch { } }
    $http.Stop()
}
