# PZViewpointOptimizer Asset Optimization Pipeline Wrapper
Write-Host "Running Asset Optimization Pipeline (OPT-1, OPT-2, OPT-3)..." -ForegroundColor Cyan
python .\scripts\optimize_assets.py
if ($LASTEXITCODE -eq 0) {
    Write-Host "Asset optimization completed successfully!" -ForegroundColor Green
} else {
    Write-Host "Asset optimization encountered errors (Exit code $LASTEXITCODE)!" -ForegroundColor Red
}
