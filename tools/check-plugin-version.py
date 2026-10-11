"""Validate independent APK display version against the pinned shared source."""
import re
import sys
import tomllib
from pathlib import Path
version = sys.argv[1]
if not re.fullmatch(r'\d+\.\d+\.\d+(?:-rc[1-9]\d?)?', version):
    raise ValueError('Expected semver or compact RC version')
root = Path(__file__).resolve().parents[1]
expected = tomllib.loads((root/'qiwo-companion/mobile-core/Cargo.toml').read_text())['package']['version']
if version.split('-')[0] != expected:
    raise ValueError('Plugin version does not match pinned shared core')
parts = [int(p) for p in version.split('-')[0].split('.')]
if any(p > 99 for p in parts):
    raise ValueError('Plugin version component exceeds Android version-code allocation')
if '-rc' in version and int(version.split('-rc')[1]) not in range(1,90):
    raise ValueError('RC stage exceeds Android version-code allocation')
print('Independent plugin version validated:',version)
