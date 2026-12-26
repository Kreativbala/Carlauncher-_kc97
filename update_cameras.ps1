param(
    [Parameter(Mandatory=$false, Position=0)]
    [string]$InputFile
)
$ErrorActionPreference = "Stop"
Set-Location $PSScriptRoot

if (-not $InputFile) {
    # Auto-find SpeedCam*.txt in Downloads or current folder if not specified
    $candidates = @(
        (Get-ChildItem -Path $PSScriptRoot -Filter "*speedcam*.txt" -File -ErrorAction SilentlyContinue | Where-Object { $_.Name -ne "speedcam_kg.txt" }),
        (Get-ChildItem -Path "$env:USERPROFILE\Downloads" -Filter "*speedcam*.txt" -File -ErrorAction SilentlyContinue | Sort-Object LastWriteTime -Descending)
    ) | Where-Object { $_ -ne $null } | ForEach-Object { $_ }

    if ($candidates.Count -gt 0) {
        $InputFile = $candidates[0].FullName
        Write-Host "Найден свежий файл выгрузки: $InputFile" -ForegroundColor Cyan
    } else {
        Write-Host "Использование: .\update_cameras.ps1 <путь_к_файлу_SpeedCam.txt>" -ForegroundColor Yellow
        Write-Host "Пример:        .\update_cameras.ps1 `"$env:USERPROFILE\Downloads\SpeedCam.txt`"" -ForegroundColor Yellow
        exit 1
    }
}

if (-not (Test-Path $InputFile)) {
    throw "Файл не найден: $InputFile"
}

$epoch = [int][double]::Parse((Get-Date -UFormat %s))
$isoDate = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ")
$rawLines = Get-Content -Path $InputFile -Encoding UTF8
$outLines = New-Object System.Collections.Generic.List[string]
$outLines.Add("# KC97 Cockpit SpeedCam Database (Kyrgyzstan / Navitel format)")
$outLines.Add("# DB_EPOCH: $epoch ($isoDate)")
$outLines.Add("# Format: IDX,X(lon),Y(lat),TYPE,SPEED,DIRTYPE,DIRECTION")
$outLines.Add("IDX,X,Y,TYPE,SPEED,DIRTYPE,DIRECTION")

# Allowed camera types (1=static speed, 2=traffic light cam, 3=red light, 4=avg speed, 5=mobile tripod, 11..15=lane/intersection cam)
# Filters out non-camera road hazards (101..115 speed bumps, crosswalks, curves) from MapCam exports
$allowedTypes = @(1, 2, 3, 4, 5, 11, 12, 13, 14, 15)
$idx = 1
$skippedSigns = 0

foreach ($raw in $rawLines) {
    $line = $raw.Trim()
    if ([string]::IsNullOrWhiteSpace($line) -or $line.StartsWith("#") -or $line.StartsWith(";") -or $line.StartsWith("IDX") -or $line.StartsWith("X,")) {
        continue
    }
    $parts = $line.Split(",")
    try {
        if ($parts.Length -ge 7) {
            $lon = [double]::Parse($parts[1].Trim(), [System.Globalization.CultureInfo]::InvariantCulture)
            $lat = [double]::Parse($parts[2].Trim(), [System.Globalization.CultureInfo]::InvariantCulture)
            $type = [int]$parts[3].Trim()
            $speed = [int]$parts[4].Trim()
            $dirType = [int]$parts[5].Trim()
            $dir = ([int]$parts[6].Trim()) % 360
        } elseif ($parts.Length -ge 6) {
            $lon = [double]::Parse($parts[0].Trim(), [System.Globalization.CultureInfo]::InvariantCulture)
            $lat = [double]::Parse($parts[1].Trim(), [System.Globalization.CultureInfo]::InvariantCulture)
            $type = [int]$parts[2].Trim()
            $speed = [int]$parts[3].Trim()
            $dirType = [int]$parts[4].Trim()
            $dir = ([int]$parts[5].Trim()) % 360
        } else {
            continue
        }

        if ($lat -lt -85 -or $lat -gt 85 -or $lon -lt -180 -or $lon -gt 180) { continue }
        if ($type -ge 100 -or ($type -gt 5 -and $allowedTypes -notcontains $type)) {
            $skippedSigns++
            continue
        }
        if ($speed -eq 0 -and ($type -eq 2 -or $type -eq 3)) {
            $speed = 0
        } elseif ($speed -le 0 -or $speed -gt 150) {
            $speed = 60
        }
        if ($dir -lt 0) { $dir = 0; $dirType = 0 }

        $formatted = [string]::Format(
            [System.Globalization.CultureInfo]::InvariantCulture,
            "{0},{1:F5},{2:F5},{3},{4},{5},{6}",
            $idx, $lon, $lat, $type, $speed, $dirType, $dir
        )
        $outLines.Add($formatted)
        $idx++
    } catch {
        continue
    }
}

$total = $idx - 1
if ($total -lt 5) {
    throw "В файле найдено слишком мало камер ($total). Проверьте, что скачан формат Navitel (.txt)!"
}

$utf8NoBom = New-Object System.Text.UTF8Encoding($false)
[System.IO.File]::WriteAllLines((Join-Path $PSScriptRoot "cameras\speedcam_kg.txt"), $outLines, $utf8NoBom)
[System.IO.File]::WriteAllLines((Join-Path $PSScriptRoot "assets\speedcam_kg.txt"), $outLines, $utf8NoBom)

Write-Host "Отлично! Записано камер: $total (отфильтровано лежачих/знаков: $skippedSigns)." -ForegroundColor Green

git add cameras/speedcam_kg.txt assets/speedcam_kg.txt
$diff = git status --porcelain cameras/speedcam_kg.txt assets/speedcam_kg.txt
if ($diff) {
    git commit -m "Update SpeedCam database ($total cameras)"
    git push origin main
    Write-Host "База успешно загружена на GitHub!" -ForegroundColor Green
    Write-Host "Теперь в машине нажмите на карте: 📷 Камеры -> 🔄 Обновить базу камер с GitHub" -ForegroundColor Cyan
} else {
    Write-Host "База на GitHub уже совпадает с этим файлом ($total камер)." -ForegroundColor Yellow
}
