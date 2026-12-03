$ErrorActionPreference = "Stop"

$root = (Resolve-Path (Join-Path $PSScriptRoot ".."))
$venv = Join-Path $root ".venv-omnivoice"
$python = Join-Path $venv "Scripts\python.exe"
$model = Join-Path $root "tmp\omnivoice-model"

if (-not (Test-Path $python)) {
    uv venv --python 3.11 $venv
}

uv pip install --python $python `
    --extra-index-url https://download.pytorch.org/whl/cu128 `
    "torch==2.8.0" "torchaudio==2.8.0"
uv pip install --python $python -r (Join-Path $PSScriptRoot "omnivoice-requirements.txt")

& $python -c "from huggingface_hub import snapshot_download; snapshot_download(repo_id='k2-fsa/OmniVoice', local_dir=r'$model')"

Write-Output "OmniVoice is ready: $model"
