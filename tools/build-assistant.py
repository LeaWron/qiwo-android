"""Build pinned shared-assistant assets and JNI libraries for Android."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import platform
import shutil
import subprocess
import tomllib

TARGETS = {
    'arm64-v8a': ('aarch64-linux-android', 'aarch64-linux-android'),
    'armeabi-v7a': ('armv7-linux-androideabi', 'armv7a-linux-androideabi'),
    'x86': ('i686-linux-android', 'i686-linux-android'),
    'x86_64': ('x86_64-linux-android', 'x86_64-linux-android'),
}


def build(source, ndk, assets, libraries, abis, ui=None):
    source = source.resolve()
    ui = (ui or source / 'dist').resolve()
    core = source / 'mobile-core'
    contract=json.loads((core/'commands.json').read_text())
    import re
    commands=(Path(__file__).resolve().parents[1]/'app/src/main/java/org/fcitx/fcitx5/android/qiwo/assistant/AssistantCommands.kt').read_text()
    implemented=set(re.findall(r'"([a-z_]+)"\s*(?:,|->)',commands))
    if not set(contract['commands']) <= implemented:
        raise ValueError('Android adapter does not implement shared assistant contract: '+str(set(contract['commands'])-implemented))
    version = tomllib.loads((core / 'Cargo.toml').read_text())['package']['version']
    desktop_version = tomllib.loads((source / 'src-tauri/Cargo.toml').read_text())['package']['version']
    if version != desktop_version:
        raise ValueError('mobile and desktop assistant versions must match')
    commit = subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=source, text=True).strip()
    host = {'Linux': 'linux-x86_64', 'Darwin': 'darwin-x86_64', 'Windows': 'windows-x86_64'}[platform.system()]
    tools = ndk.resolve() / 'toolchains/llvm/prebuilt' / host / 'bin'
    if not tools.is_dir():
        raise ValueError('Android NDK compiler directory is missing: ' + str(tools))
    env = dict(os.environ, RUSTUP_TOOLCHAIN='stable', CARGO_BUILD_JOBS=os.environ.get('CARGO_BUILD_JOBS', '4'), QIWO_ASSISTANT_SOURCE_COMMIT=commit)
    digests = {}
    for abi in abis:
        target, compiler = TARGETS[abi]
        subprocess.run(['rustup', 'target', 'add', target], env=env, check=True)
        linker = tools / (compiler + '23-clang' + ('.cmd' if host.startswith('windows') else ''))
        prefix = target.upper().replace('-', '_')
        settings = dict(env)
        settings['CARGO_TARGET_' + prefix + '_LINKER'] = str(linker)
        settings['CC_' + target.replace('-', '_')] = str(linker)
        settings['AR_' + target.replace('-', '_')] = str(tools / ('llvm-ar.exe' if host.startswith('windows') else 'llvm-ar'))
        settings['CARGO_ENCODED_RUSTFLAGS'] = '\x1f'.join(['-C', 'link-arg=-Wl,-z,max-page-size=16384'])
        subprocess.run(['cargo', 'build', '--locked', '--release', '--manifest-path', str(core/'Cargo.toml'), '--target', target], env=settings, check=True)
        binary = core / 'target' / target / 'release/libqiwo_assistant_core.so'
        destination = libraries / abi / binary.name
        destination.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(binary, destination)
        digests[abi] = hashlib.sha256(destination.read_bytes()).hexdigest()
    directory = assets / 'assistant'
    directory.mkdir(parents=True, exist_ok=True)
    for name in ['index.html', 'mobile-host.js']:
        shutil.copy2(ui/name, directory/name)
    (directory/'source.json').write_text(json.dumps({'version': version, 'sourceCommit': commit, 'api': 1, 'hostApi': 1, 'libraries': digests})+'\n')


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--source', type=Path, required=True)
    parser.add_argument('--ui', type=Path, help='Override the shared UI asset directory')
    parser.add_argument('--ndk', type=Path, required=True)
    parser.add_argument('--assets', type=Path, required=True)
    parser.add_argument('--libraries', type=Path, required=True)
    parser.add_argument('--abis', default=','.join(TARGETS))
    args = parser.parse_args()
    build(args.source, args.ndk, args.assets, args.libraries, args.abis.split(','), args.ui)
