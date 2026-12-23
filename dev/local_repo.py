"""dev/jars のjarから、試験用のMavenリポジトリを組む。Maven Centralへ何度も取りに行かないため（回数の制限にかかる）。
使い方: python3 dev/local_repo.py <作る場所>   説明ファイル（POM）は、要る項目だけを書いた試験用のもの。"""
import hashlib, pathlib, re, shutil, sys
ROOT = pathlib.Path(__file__).parent.parent
NEEDS = {'postgresql': ['org.checkerframework:checker-qual:3.55.1'], 'mysql-connector-j': ['com.google.protobuf:protobuf-java:4.36.1']}


def build(dest):
    src = (ROOT / 'cli/src/main/java/dbmcp/cli/Catalog.java').read_text()
    items = re.findall(r'new Catalog\("[^"]+", "[^"]+", "([^"]+)", "([^"]+)", "([^"]+)"', src)
    items += [tuple(x.split(':')) for v in NEEDS.values() for x in v]
    for g, a, v in items:
        jar = ROOT / f'dev/jars/{a}-{v}.jar'
        if not jar.exists():
            sys.exit(f'{jar} がありません。Maven Centralの {g}:{a}:{v} を、一度だけ取って置いてください')
        d = pathlib.Path(dest, *g.split('.'), a, v); d.mkdir(parents=True, exist_ok=True)
        shutil.copy(jar, d / jar.name)
        dep = ''.join('<dependency><groupId>%s</groupId><artifactId>%s</artifactId><version>%s</version><scope>runtime</scope></dependency>' % tuple(x.split(':')) for x in NEEDS.get(a, []))
        dep += '<dependency><groupId>none</groupId><artifactId>optional-part</artifactId><version>1</version><optional>true</optional></dependency>'
        (d / f'{a}-{v}.pom').write_text(f'<project><modelVersion>4.0.0</modelVersion><groupId>{g}</groupId><artifactId>{a}</artifactId><version>{v}</version><dependencies>{dep}</dependencies></project>')
        for f in list(d.glob('*.jar')) + list(d.glob('*.pom')):
            pathlib.Path(str(f) + '.sha1').write_text(hashlib.sha1(f.read_bytes()).hexdigest())


if __name__ == '__main__':
    build(sys.argv[1])
