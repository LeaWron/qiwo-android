"""Refuse publishing incompatible, incorrectly signed, or incomplete plugin APKs."""
import os
from pathlib import Path
import re
import subprocess
import sys
import zipfile
root = Path(__file__).resolve().parents[1]
sdk = Path(os.environ.get('ANDROID_HOME') or os.environ['ANDROID_SDK_ROOT'])
tools = sorted((sdk/'build-tools').iterdir(), key=lambda p: [int(x) for x in p.name.split('.')])[-1]
expected = '1c1b542012c0a362445ec828e7acb76bcbe238cc39bc5b30bf920f98c0ab0780'
version = sys.argv[1]
parts=[int(p) for p in version.split('-')[0].split('.')]
stage=int(version.split('-rc')[1]) if '-rc' in version else 90
base=parts[0]*1000000+parts[1]*10000+parts[2]*100+stage
abis = {'armeabi-v7a': 1, 'arm64-v8a': 2}
files=list((root/'plugin/assistant/build/outputs/apk/release').glob('*.apk'))
if len(files) != len(abis):
    raise ValueError(f"Expected one APK per supported ABI: {', '.join(abis)}")
seen=set()
for file in files:
    cert=subprocess.check_output([str(tools/'apksigner'),'verify','--print-certs',str(file)],text=True)
    if not re.search('certificate SHA-256 digest: '+expected,cert,re.I):raise ValueError('APK signer differs from existing input-method certificate')
    metadata=subprocess.check_output([str(tools/'aapt'),'dump','badging',str(file)],text=True)
    abi=next((a for a in abis if f'-{a}-' in file.name),None)
    if abi is None or abi in seen:raise ValueError('Invalid or duplicate APK ABI')
    with zipfile.ZipFile(file) as apk:
        if f'lib/{abi}/libqiwo_assistant_core.so' not in apk.namelist():
            raise ValueError(f'Native assistant ABI does not match {file.name}')
    seen.add(abi)
    if f"name='com.qiwo.inputmethod.plugin.assistant'" not in metadata or f"versionName='{version}'" not in metadata or f"versionCode='{base*10+abis[abi]}'" not in metadata:raise ValueError('APK package or version differs from release')
    print('Verified independent plugin identity, version and original signer:',file.name)
