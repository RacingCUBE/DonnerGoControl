# Donner Go PC

Windows program (Python 3.12, tkinter + bleak) to control the Donner Go amp over
Bluetooth LE. Same protocol and features as the Android app in the parent folder.

## Setup
```
python -m venv venv
venv\Scripts\pip install -r requirements.txt
```
Start with `Donner Go PC.bat` (runs `venv\Scripts\pythonw.exe donner_go_pc.py`).

The program writes every packet to `amp_log.txt` (cleared above 1 MB) and keeps
preset names in `preset_names.json`, both next to the script.
The amp accepts one BLE connection at a time: close this program before using the phone app.
