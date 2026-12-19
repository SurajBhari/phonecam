#!/usr/bin/env bash
# Builds PhoneCam.exe (PyInstaller) and dist/PhoneCam-Setup.exe (Inno Setup).
# Needs: python with pillow + pyinstaller, Inno Setup 6.
set -euo pipefail
cd "$(dirname "$0")"

python -m PyInstaller --noconfirm --clean --windowed --name PhoneCam \
  --icon "$(pwd -W)/phonecam/icon.ico" \
  --add-data "$(pwd -W)/phonecam/icon.ico;phonecam" \
  --distpath build/dist --workpath build/work --specpath build \
  main.py

ISCC="${ISCC:-$LOCALAPPDATA/Programs/Inno Setup 6/ISCC.exe}"
[ -f "$ISCC" ] || ISCC="C:/Program Files (x86)/Inno Setup 6/ISCC.exe"
# antivirus sometimes locks the fresh setup file while Inno writes its icon: retry
for i in 1 2 3 4 5; do "$ISCC" -Q installer.iss && break; echo "retrying installer build ($i)"; sleep 3; done
cp build/installer/PhoneCam-Setup.exe ../dist/
echo "Built ../dist/PhoneCam-Setup.exe"
