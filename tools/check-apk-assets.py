"""Check every descriptor file against the signed APK, including its SHA-256."""
import argparse
import fnmatch
import hashlib
import json
from pathlib import Path
import zipfile

RIME = 'usr/share/rime-data/'
REQUIRED = [
    'lua/spelling_correction_gate.lua',
    'lua/inline_en_processor.lua',
    'lua/inline_en_segmentor.lua',
    'lua/inline_en_translator.lua',
    'qiwo_grammar.yaml',
]
RETIRED = ['bopomofo*.schema.yaml', 'cangjie5*', 'luna_pinyin*', 'terra_pinyin*']
RIME_SOURCE = Path(__file__).resolve().parents[1] / 'lib/fcitx5-rime/src/main/data/qiwo-rime-data'


def check(apk):
    with zipfile.ZipFile(apk) as archive:
        names = set(archive.namelist())
        descriptor = json.loads(archive.read('assets/descriptor.json'))
        files = {path: digest for path, digest in descriptor['files'].items() if digest}
        missing = [path for path in files if 'assets/' + path not in names]
        mismatched = [path for path, digest in files.items()
                      if path not in missing and hashlib.sha256(archive.read('assets/' + path)).hexdigest() != digest]
        if not RIME_SOURCE.is_dir():
            raise ValueError('Current Rime source inventory is unavailable')
        retired = [path for path, digest in descriptor['files'].items() if path.startswith(RIME)
                   and (any(fnmatch.fnmatchcase(path[len(RIME):], pattern) for pattern in RETIRED)
                        or (digest and not (RIME_SOURCE / path[len(RIME):]).is_file()))]
        required_missing = [RIME + path for path in REQUIRED
                            if RIME + path not in files or 'assets/' + RIME + path not in names]
        hotwords = [path for path in files if path.startswith(RIME + 'hotwords/')]
        undeclared = [name[7:] for name in names if name.startswith('assets/usr/')
                      and not name.endswith('/') and name[7:] not in files]
        result = dict(apk=str(apk), files=len(files), missing=len(missing),
                      hash_mismatch=len(mismatched), retired=len(retired),
                      required_missing=len(required_missing), hotwords_files=len(hotwords),
                      undeclared=len(undeclared))
        print(json.dumps(result, ensure_ascii=False))
        failures = missing + mismatched + retired + required_missing + undeclared
        if failures or not hotwords:
            raise ValueError('Asset consistency check failed: ' + ', '.join(failures[:20]))
        return result


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('apk', type=Path, nargs='+')
    args = parser.parse_args()
    for apk in args.apk:
        check(apk)
