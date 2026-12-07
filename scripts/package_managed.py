#!/usr/bin/env python3
"""Build a fresh standalone Managed package. Existing output is never replaced."""
import argparse
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import shutil
import subprocess
import sys
import tempfile
import re
import tarfile
import zipfile
import xml.etree.ElementTree as ET


PRODUCT_CLASSES = (
    'io/github/ohyusu/longo/service/ManagedServiceMain.class',
    'io/github/ohyusu/longo/producthost/session/ManagedWorkspaceServiceBootstrap.class',
    'io/github/ohyusu/longo/producthost/session/ManagedSessionProductHost.class',
    'io/github/ohyusu/longo/producthost/session/GitResourceWorkerMain.class',
    'io/github/ohyusu/longo/appserver/LongoAppServerMain.class',
    'io/github/ohyusu/longo/web/LongoWebMain.class',
    'io/github/ohyusu/longo/client/AgentClient.class',
    'com/alibaba/compileflow/durable/postgres/PostgresDurableStore.class',
)
PRODUCT_RESOURCES = ('web/', 'web/index.html')
POSTGRES_RESOURCES = (
    'db/compileflow-durable/postgres/migration/',
    'db/compileflow-durable/postgres/migration/V1__durable_kernel.sql',
)


def file_digest(path):
    with path.open('rb') as source:
        digest = hashlib.sha256()
        for block in iter(lambda: source.read(1024 * 1024), b''):
            digest.update(block)
        return digest.hexdigest()


def regular_input(path):
    if path.is_symlink() or not path.is_file():
        raise ValueError('Input must be a regular file: ' + str(path))
    return path.resolve(strict=True)


def product_inputs(args):
    """Read one explicit repository closure; never resolve, rebuild or merge graphs."""
    repository = args.maven_repository.resolve(strict=True)
    raw = json.loads(regular_input(args.product_classpath).read_text())
    if not isinstance(raw, list) or not 1 <= len(raw) <= 512 or not all(isinstance(v, str) for v in raw):
        raise ValueError('Product classpath must be an ordered JSON array of 1..512 absolute JAR paths')
    rows, names, artifacts, present = [], set(), set(), {}
    versions = {}
    for value in raw:
        original = Path(value)
        if not original.is_absolute():
            raise ValueError('Product classpath entries must be absolute')
        jar = regular_input(original)
        if not jar.is_relative_to(repository):
            raise ValueError('Every JAR must come from the one explicitly selected Maven repository')
        parts = jar.relative_to(repository).parts
        if len(parts) < 4 or not re.fullmatch(r'[A-Za-z0-9][A-Za-z0-9._+-]*\.jar', jar.name):
            raise ValueError('Invalid repository JAR path')
        group, artifact, version = '.'.join(parts[:-3]), parts[-3], parts[-2]
        if jar.name != artifact + '-' + version + '.jar' or re.search(r'(?:testkit|test-fixture|conformance)|-tests$', artifact):
            raise ValueError('Only main runtime JARs are accepted')
        identity = group + ':' + artifact
        if jar.name in names or identity in artifacts:
            raise ValueError('Duplicate runtime artifact or colliding JAR filename')
        names.add(jar.name); artifacts.add(identity)
        if group in ('io.github.ohyusu.longo', 'com.alibaba.compileflow'):
            family = 'Longo' if group == 'io.github.ohyusu.longo' else 'CF'
            if family in versions and versions[family] != version:
                raise ValueError('Mixed first-party runtime versions')
            versions[family] = version
        with zipfile.ZipFile(jar) as archive:
            entries = archive.namelist()
            if len(set(entries)) != len(entries):
                raise ValueError('Duplicate JAR entries')
            if any(name.startswith('test-classes/') or (name.startswith(('io/github/ohyusu/longo/', 'com/alibaba/compileflow/'))
                    and ('/testkit/' in name or '/conformance/' in name)) for name in entries):
                raise ValueError('Test assembly must not enter the product package')
            # A manifest Class-Path would let Java append undeclared JARs.
            for name in entries:
                if name.lower() == 'meta-inf/manifest.mf':
                    main = archive.read(name).decode('utf-8').replace('\r\n', '\n').replace('\r', '\n').split('\n\n', 1)[0]
                    unfolded = []
                    for line in main.split('\n'):
                        if line.startswith(' ') and unfolded:
                            unfolded[-1] += line[1:]
                        else:
                            unfolded.append(line)
                    if any(line.partition(':')[0].lower() == 'class-path' and line.partition(':')[2].strip() for line in unfolded):
                        raise ValueError('Manifest Class-Path cannot extend the ordered runtime closure')
            for name in PRODUCT_CLASSES + PRODUCT_RESOURCES + POSTGRES_RESOURCES:
                if name in entries:
                    present[name] = present.get(name, 0) + 1
            if 'io/github/ohyusu/longo/web/LongoWebMain.class' in entries:
                if not all(name in entries for name in PRODUCT_RESOURCES):
                    raise ValueError('Web entry must contain its bundled browser resources')
            if 'com/alibaba/compileflow/durable/postgres/PostgresDurableStore.class' in entries:
                # Flyway enumerates the directory through ClassLoader.getResources. A SQL
                # file alone survives byte checks but is undiscoverable without this ZIP entry.
                if not all(name in entries for name in POSTGRES_RESOURCES):
                    raise ValueError('PostgreSQL entry must contain discoverable migration directory and SQL')
        rows.append({'source': jar, 'path': 'lib/' + jar.name, 'sha256': file_digest(jar),
                     'coordinate': identity + ':' + version})
    if any(present.get(name) != 1 for name in PRODUCT_CLASSES + PRODUCT_RESOURCES + POSTGRES_RESOURCES):
        raise ValueError('The closure must contain each fixed service/AppServer/Web/worker entry and resource exactly once')
    sdk = regular_input(args.sdk_package)
    if not re.fullmatch(r'[A-Za-z0-9][A-Za-z0-9._+-]*\.tgz', sdk.name):
        raise ValueError('SDK input must be a named npm tarball')
    sdk_sha = file_digest(sdk)
    if not re.fullmatch(r'[0-9a-f]{64}', args.sdk_sha256) or sdk_sha != args.sdk_sha256:
        raise ValueError('SDK tarball does not match the explicitly selected SHA-256')
    with tarfile.open(sdk, 'r:gz') as archive:
        members = archive.getmembers()
        names = [member.name for member in members]
        if len(set(names)) != len(names) or len(names) > 10000 or sum(member.size for member in members) > 512 * 1024 * 1024:
            raise ValueError('Invalid SDK archive entries')
        for member in members:
            path = PurePosixPath(member.name)
            if path.is_absolute() or '..' in path.parts or path.parts[:1] != ('package',) or not (member.isfile() or member.isdir()):
                raise ValueError('SDK archive contains a nonregular or escaping entry')
        package = json.load(archive.extractfile('package/package.json'))
        exports = package.get('exports')
        if package.get('name') != '@ohyusu/longo-app-client' or not isinstance(exports, dict) or '.' not in exports:
            raise ValueError('The SDK must be the first-party installable App Protocol package')
        regular_names = {member.name for member in members if member.isfile()}
        for entry in exports.values():
            if not isinstance(entry, dict) or set(entry) != {'types', 'import', 'default'}:
                raise ValueError('SDK requires explicit packaged imports and declarations')
            for target in entry.values():
                if not isinstance(target, str) or not target.startswith('./dist/') or '..' in PurePosixPath(target).parts or 'package/' + target[2:] not in regular_names:
                    raise ValueError('SDK export is not inside the tarball')
    return rows, sdk, sdk_sha, versions


def package_product(args, repo):
    """Copy fixed products with an exclusive output claim and byte-for-byte fences."""
    if args.maven_arguments:
        raise ValueError('Product assembly does not accept Maven arguments or perform a build')
    destination = args.output.absolute()
    if destination.exists() or destination.is_symlink():
        raise ValueError('Output must be a new directory')
    destination = destination.parent.resolve(strict=True) / destination.name
    if ':' in str(destination) or '\n' in str(destination):
        raise ValueError('Unsupported classpath directory')
    rows, sdk, sdk_sha, versions = product_inputs(args)
    templates = [repo / 'packaging/managed/bin/longo', repo / 'packaging/managed/README.md',
                 repo / 'packaging/managed/README.zh.md', repo / 'LICENSE', repo / 'NOTICE']
    template_hashes = {path: file_digest(regular_input(path)) for path in templates}
    # mkdir claims a previously nonexistent output atomically; rename could replace
    # another owner's empty directory. Cleanup only releases this exact inode.
    destination.mkdir(mode=0o755)
    owner = destination.stat().st_dev, destination.stat().st_ino
    try:
        (destination / 'lib').mkdir(); (destination / 'sdk').mkdir(); (destination / 'bin').mkdir()
        for row in rows:
            shutil.copyfile(row['source'], destination / row['path'])
            if file_digest(destination / row['path']) != row['sha256'] or file_digest(row['source']) != row['sha256']:
                raise ValueError('Runtime JAR changed during package copy')
        shutil.copyfile(sdk, destination / 'sdk' / sdk.name)
        if file_digest(destination / 'sdk' / sdk.name) != sdk_sha or file_digest(sdk) != sdk_sha:
            raise ValueError('SDK changed during package copy')
        for source, target in zip(templates, ['bin/longo', 'README.md', 'README.zh.md', 'LICENSE', 'NOTICE']):
            shutil.copyfile(source, destination / target)
            if file_digest(destination / target) != template_hashes[source] or file_digest(source) != template_hashes[source]:
                raise ValueError('Packaging source changed during copy')
        (destination / 'bin/longo').chmod(0o755)
        (destination / 'classpath.list').write_text(''.join(row['path'] + '\n' for row in rows))
        manifest = {'schema': 'cfa.managed-product-distribution/1', 'qualification': 'NOT_GRANTED',
                    'provenance': 'EXPLICIT_PREBUILT_INPUTS', 'versions': versions,
                    'runtime': [{key: value for key, value in row.items() if key != 'source'} for row in rows],
                    'sdk': {'path': 'sdk/' + sdk.name, 'sha256': sdk_sha},
                    'java': {'serviceAndAppServerMinimum': 21, 'workspaceWorkerCurrentCandidate': 17,
                             'bundled': False},
                    'configuration': 'EXTERNAL_UNCHANGED', 'authority': 'EXISTING_MANAGED_SERVICE',
                    'scope': 'PACKAGE_ONLY_NO_EXECUTION_OR_QUALIFICATION'}
        (destination / 'distribution.json').write_text(json.dumps(manifest, indent=2) + '\n')
        checks = {str(path.relative_to(destination)): file_digest(path)
                  for path in sorted(destination.rglob('*')) if path.is_file()}
        (destination / 'package.sha256.json').write_text(json.dumps(checks, sort_keys=True, indent=2) + '\n')
        checks['package.sha256.json'] = file_digest(destination / 'package.sha256.json')
        (destination / 'SHA256SUMS').write_text(''.join(value + '  ' + name + '\n' for name, value in sorted(checks.items())))
        # Read back every shipped file, then fence every original input once more.
        if any(file_digest(destination / name) != value for name, value in checks.items()):
            raise ValueError('Packaged bytes changed before completion')
        if (any(file_digest(row['source']) != row['sha256'] for row in rows) or file_digest(sdk) != sdk_sha
                or any(file_digest(path) != expected for path, expected in template_hashes.items())):
            raise ValueError('Original artifacts changed before completion')
    except BaseException:
        if destination.exists() and not destination.is_symlink() and (destination.stat().st_dev, destination.stat().st_ino) == owner:
            shutil.rmtree(destination)
        raise
    print('Managed product package (qualification NOT_GRANTED):', destination)


def managed_example_jar(repo):
    """Use the declared reactor version, never a hard-coded development suffix."""
    ns = {'m': 'http://maven.apache.org/POM/4.0.0'}
    root = ET.parse(repo / 'pom.xml').getroot()
    module = repo / 'examples/longo-example-managed'
    pom = ET.parse(module / 'pom.xml').getroot()
    version = root.findtext('m:version', namespaces=ns)
    parent_version = pom.findtext('m:parent/m:version', namespaces=ns)
    if (not version or not re.fullmatch(r'[A-Za-z0-9][A-Za-z0-9._-]*', version)
            or parent_version != version
            or pom.findtext('m:artifactId', namespaces=ns) != 'longo-example-managed'
            or pom.findtext('m:version', namespaces=ns) not in (None, version)):
        raise ValueError('Managed example must use the root reactor version')
    return module / 'target' / ('longo-example-managed-' + version + '.jar')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output', required=True, type=Path)
    parser.add_argument('--maven', default='mvn')
    parser.add_argument('--product-classpath', type=Path, help='Assemble the fixed Managed product from this ordered JAR JSON array; never builds')
    parser.add_argument('--maven-repository', type=Path, help='Single repository containing every prebuilt product JAR')
    parser.add_argument('--sdk-package', type=Path, help='Previously built first-party SDK npm tarball')
    parser.add_argument('--sdk-sha256', help='Exact SHA-256 of that selected SDK tarball')
    parser.add_argument('maven_arguments', nargs=argparse.REMAINDER,
                        help='Optional Maven settings/options after --; tests run unless explicitly selected/skipped.')
    args = parser.parse_args()
    repo = Path(__file__).resolve().parents[1]
    if args.product_classpath is not None:
        if args.maven_repository is None or args.sdk_package is None or args.sdk_sha256 is None:
            parser.error('--product-classpath requires --maven-repository, --sdk-package and --sdk-sha256')
        package_product(args, repo)
        return
    if args.maven_repository is not None or args.sdk_package is not None or args.sdk_sha256 is not None:
        parser.error('Fixed product options require --product-classpath')
    module = repo / 'examples/longo-example-managed'
    destination = args.output.absolute()
    if destination.exists() or destination.is_symlink():
        parser.error('Output must be a new directory')
    parent = destination.parent.resolve(strict=True)
    destination = parent / destination.name
    if ':' in str(destination) or '\n' in str(destination):
        parser.error('Unsupported classpath directory')
    options = args.maven_arguments
    if options[:1] == ['--']:
        options = options[1:]
    with tempfile.TemporaryDirectory(prefix='.longo-package-', dir=parent) as temporary:
        stage = Path(temporary) / 'runtime'
        command = [args.maven, *options, '-Pcompileflow-durable', '-pl',
                   'examples/longo-example-managed', '-am',
                   '-Dmanaged.runtime.directory=' + str(stage), 'package']
        subprocess.run(command, cwd=repo, check=True)
        own = managed_example_jar(repo)
        shutil.copy2(regular_input(own), stage / 'lib' / ('io.github.ohyusu.longo.' + own.name))
        (stage / 'bin').mkdir()
        shutil.copy2(module / 'bin/longo', stage / 'bin/longo')
        (stage / 'bin/longo').chmod(0o755)
        for name in ('README.md', 'README.zh.md'):
            shutil.copy2(regular_input(module / name), stage / name)
        java = str(Path(os.environ['JAVA_HOME']) / 'bin/java') if os.environ.get('JAVA_HOME') else 'java'
        # Only package inspection uses wildcard expansion. Release preparation and execution use classpath.list.
        subprocess.run([java, '-cp', str(stage / 'lib/*'),
                        'io.github.ohyusu.longo.example.managed.ManagedPackageCli', str(stage)], check=True)
        manifest = {str(file.relative_to(stage)): hashlib.sha256(file.read_bytes()).hexdigest()
                    for file in sorted(stage.rglob('*')) if file.is_file()}
        (stage / 'package.sha256.json').write_text(json.dumps(manifest, sort_keys=True, indent=2) + '\n')
        if destination.exists() or destination.is_symlink():
            raise RuntimeError('Output appeared during packaging')
        if os.name == 'nt':
            # Windows rename already refuses an existing destination.
            stage.rename(destination)
        else:
            subprocess.run([sys.executable, str(repo / 'scripts/publish-new-directory.py'),
                            str(stage), str(destination)], check=True)
    print('Managed PREVIEW package:', destination)


if __name__ == '__main__':
    main()
