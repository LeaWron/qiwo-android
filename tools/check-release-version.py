"""Reject tags with mismatched names or non-increasing Android installation codes."""
from pathlib import Path
import re
import subprocess
import sys

source = 'build-logic/convention/src/main/kotlin/Versions.kt'
tag = sys.argv[1]
version = tag.removeprefix('android-v')
if not tag.startswith('android-v') or not re.fullmatch(r'\d+\.\d+\.\d+(?:-[0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*)?', version):
    raise ValueError('Invalid Android release tag')
text = Path(source).read_text()
name = re.search(r'baseVersionName\s*=\s*"([^"]+)"', text)[1]
code = int(re.search(r'baseVersionCode\s*=\s*(\d+)', text)[1])
if name != version:
    raise ValueError(f'Tag {version} differs from source version {name}')
for previous in subprocess.check_output(['git', 'tag', '-l', 'android-v*'], text=True).splitlines():
    if previous == tag:
        continue
    older = subprocess.check_output(['git', 'show', f'{previous}:{source}'], text=True)
    old_code = int(re.search(r'baseVersionCode\s*=\s*(\d+)', older)[1])
    if code <= old_code:
        raise ValueError(f'Installation code {code} must exceed {previous} ({old_code}), including RC releases')
print(f'Validated Android {version}, installation code base {code}')
