#!/usr/bin/env bash
# Builds PhoneCam.exe (PyInstaller) and dist/PhoneCam-Setup.exe (Inno Setup).
# Needs: python with pillow + pywebview + pyinstaller, Inno Setup 6, internet (first build only).
set -euo pipefail
cd "$(dirname "$0")"
HERE="$(pwd -W)"
VERSION=$(python -c "import phonecam; print(phonecam.VERSION)")

# Microsoft's WebView2 bootstrapper: the installer runs it only on PCs without the runtime
mkdir -p redist
[ -f redist/MicrosoftEdgeWebview2Setup.exe ] || \
  curl -sSL -o redist/MicrosoftEdgeWebview2Setup.exe "https://go.microsoft.com/fwlink/p/?LinkId=2124703"

# clear old output ourselves: antivirus briefly locks fresh files, which breaks PyInstaller's --clean
for i in 1 2 3 4 5; do rm -rf build/work build/dist 2>/dev/null && break; sleep 3; done

python -m PyInstaller --noconfirm --windowed --name PhoneCam \
  --icon "$HERE/phonecam/icon.ico" \
  --add-data "$HERE/phonecam/icon.ico;phonecam" \
  --add-data "$HERE/phonecam/ui;phonecam/ui" \
  --exclude-module numpy --exclude-module tkinter \
  --distpath build/dist --workpath build/work --specpath build \
  main.py

ISCC="${ISCC:-$LOCALAPPDATA/Programs/Inno Setup 6/ISCC.exe}"
[ -f "$ISCC" ] || ISCC="C:/Program Files (x86)/Inno Setup 6/ISCC.exe"
# antivirus sometimes locks the fresh setup file while Inno writes its icon: retry
for i in 1 2 3 4 5; do "$ISCC" -Q "-DAppVersion=$VERSION" installer.iss && break; echo "retrying installer build ($i)"; sleep 3; done
cp build/installer/PhoneCam-Setup.exe ../dist/
echo "Built ../dist/PhoneCam-Setup.exe ($VERSION)"
