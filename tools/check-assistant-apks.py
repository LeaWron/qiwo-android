"""Verify that each APK contains the pinned shared UI and exact native core bytes."""
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import tomllib
import zipfile

root = Path(__file__).resolve().parents[1]
source = root / 'qiwo-companion'
ui = Path(os.environ.get('QIWO_ASSISTANT_UI_DIR', source / 'dist'))
commit = subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=source, text=True).strip()
version = tomllib.loads((source / 'mobile-core/Cargo.toml').read_text())['package']['version']
module = sys.argv[2] if len(sys.argv)>2 else 'app'
files = list((root / module / 'build/outputs/apk' / sys.argv[1]).glob('*.apk'))
if not files:
    raise RuntimeError('No APKs found')
for apk in files:
    with zipfile.ZipFile(apk) as archive:
        meta = json.loads(archive.read('assets/assistant/source.json'))
        assert meta['version'] == version and meta['sourceCommit'] == commit and meta['api'] == 1
        for name in ['index.html', 'mobile-host.js']:
            assert archive.read('assets/assistant/' + name) == (ui / name).read_bytes()
        libraries = [name for name in archive.namelist() if name.endswith('/libqiwo_assistant_core.so')]
        assert len(libraries) == 1
        lib = libraries[0]
        abi = lib.split('/')[1]
        data = archive.read(lib)
        assert hashlib.sha256(data).hexdigest() == meta['libraries'][abi], 'JNI bytes differ from source receipt: ' + apk.name
        assert commit.encode() in data
    print('Verified shared assistant source, UI and JNI bytes:', apk.name)
