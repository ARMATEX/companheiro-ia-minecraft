"""Compila a versao do companheiro para Minecraft 26.1.2 (NeoForge), sem Gradle."""
import json, re, shutil, subprocess, sys, zipfile
from pathlib import Path
HERE = Path(__file__).resolve().parent
JDK = next((HERE.parent / 'java25').glob('jdk-25*'))
LIB = Path.home() / 'curseforge/minecraft/Install/libraries'
VERSION = '1.21.0-seguro1'

def main():
    out = HERE / 'build/classes'
    shutil.rmtree(HERE / 'build', ignore_errors=True)
    out.mkdir(parents=True)
    ids = Path.home() / 'curseforge/minecraft/Install/versions'
    jars, falta = [], []
    for v in ('26.1.2', 'neoforge-26.1.2.130'):
        for l in json.loads((ids / v / f'{v}.json').read_text('utf-8'))['libraries']:
            path = (l.get('downloads', {}).get('artifact') or {}).get('path')
            if path and (LIB / path).exists():
                jars.append(LIB / path)
            elif path and not any(x in path for x in ('natives', 'linux', 'osx', 'objc')):
                # O perfil ainda nao foi aberto: usa outra versao da mesma biblioteca, so para compilar.
                other = [j for base in (LIB, HERE.parent / 'client-test/libraries') for j in (base / Path(path).parent.parent).rglob('*.jar') if 'natives' not in j.name]
                falta.append((path, l['downloads']['artifact'].get('size', 0), bool(other)))
                jars += other[-1:]
    if falta:
        jars.insert(0, HERE / 'stubs-classes')
        print('PROVISORIO:', len(falta), 'bibliotecas do 26.1.2 ausentes')
    neo = LIB / 'net/neoforged'
    jars += [neo / 'minecraft-client-patched/26.1.2.130/minecraft-client-patched-26.1.2.130.jar',
             neo / 'neoforge/26.1.2.130/neoforge-26.1.2.130-universal.jar']
    # O núcleo (Java puro, --release 17) entra em todo jar, junto com o código do jogo.
    sources = sorted([*(HERE / 'src').rglob('*.java'), *(HERE / 'nucleo/src/main/java').rglob('*.java')])
    args = ['--release', '25', '-proc:none', '-encoding', 'utf8', '-Xlint:none', '-Xmaxerrs', '3000',
            '-classpath', ';'.join(map(str, dict.fromkeys(jars))), '-d', str(out), *map(str, sources)]
    argfile = HERE / 'build/javac.args'
    argfile.write_text('\n'.join(json.dumps(a) for a in args), 'utf-8')
    r = subprocess.run([str(JDK / 'bin/javac.exe'), '@' + str(argfile)], capture_output=True, text=True, encoding='utf-8', errors='replace')
    (HERE / 'build/erros.txt').write_text(r.stderr, 'utf-8')
    if r.returncode:
        print(r.stderr.strip().splitlines()[-1])
        return 1
    props = dict(mod_id='claudecompanion', mod_name='Claude Companion', mod_version=VERSION, mod_authors='Kxinha', mod_license='MIT',
                 mod_description='Companheiro de IA. Fork local protegido, adaptado para 26.1.2.',
                 neo_version_range='[26.1.2,)', loader_version_range='[1,)', minecraft_version_range='[26.1.2,26.2)')
    toml = re.sub(r'\$\{(\w+)\}', lambda m: props[m.group(1)], (HERE / 'neoforge.mods.toml').read_text('utf-8'))
    jar = HERE / f'claudecompanion-neoforge-26.1.2-{VERSION}.jar'
    with zipfile.ZipFile(jar, 'w', zipfile.ZIP_DEFLATED) as z:
        z.writestr('META-INF/MANIFEST.MF', f'Manifest-Version: 1.0\r\nImplementation-Version: {VERSION}\r\n\r\n')
        z.writestr('META-INF/neoforge.mods.toml', toml)
        z.write(HERE / 'LICENSE', 'LICENSE')
        z.write(HERE / 'res/claudecompanion.mixins.json', 'claudecompanion.mixins.json')
        for base in (HERE / 'src', HERE / 'nucleo/src/main/java'):  # recursos (painel.html) junto das classes
            for p in sorted(base.rglob('*.html')):
                z.write(p, p.relative_to(base).as_posix())
        for p in sorted(out.rglob('*.class')):
            z.write(p, p.relative_to(out).as_posix())
    print('compilado', jar.name, jar.stat().st_size, 'bytes')

if __name__ == '__main__':
    sys.exit(main())
