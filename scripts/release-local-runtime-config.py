"""Explicit synthetic formal release with conservative activation acknowledgement.

Only immutable Git tool sources, locked offline formal checks and one fixed JVM
main are invoked. An uncertain activation is UNCONFIRMED, never a no-effect claim.
"""
from pathlib import Path
from datetime import datetime, timezone
from urllib.parse import urlsplit
import ctypes
from ctypes import wintypes
import hashlib
import json
import os
import re
import stat
import subprocess
import sys
import tempfile
import time

TOOL_FILES = tuple('tools/config_artifact/' + name for name in
                   ('config_artifact.py', 'schema_export.py', 'pyproject.toml', 'uv.lock'))
INPUT_FIELDS = {'formatVersion', 'python', 'uv', 'git', 'java', 'toolRepo', 'toolCommit',
                'schemaRepo', 'configRepo', 'classpathFile', 'classpathSha256'}
DECLARATION_FIELDS = {'formatVersion', 'endpoint', 'table', 'namespace', 'operationId',
                      'expectedGeneration', 'artifactDirectory', 'artifactSha256',
                      'schemaSha256', 'sourceCommit', 'sourcePath', 'schemaCommit'}
DIGEST = re.compile(r'[0-9a-f]{64}')
COMMIT = re.compile(r'(?:[0-9a-f]{40}|[0-9a-f]{64})')
MAIN = 'com.floating.lyrics.core.config.LocalRuntimeConfigCli'
STAGE_LIMITS = {'formal-build': 30, 'formal-verify': 30, 'activation': 25}
MAX_JSON = 65_536
MAX_ARTIFACT = 1_048_576
# Process-local admission boundary, not a durable acknowledgement or retry token.
_activation_may_have_run = False


class Rejected(Exception):
    def __init__(self, outcome='INVALID_COMMAND', code=64):
        self.outcome, self.code = outcome, code


def require(condition, outcome='INVALID_COMMAND', code=64):
    if not condition:
        raise Rejected(outcome, code)


def utc():
    return datetime.now(timezone.utc).isoformat()


def native(path):
    """Extended Windows spelling for filesystem operations, not an input fallback."""
    text = str(path)
    if os.name != 'nt' or text.startswith('\\\\?\\'):
        return text
    return '\\\\?\\UNC\\' + text[2:] if text.startswith('\\\\') else '\\\\?\\' + text


def ordinary(path):
    text = str(path)
    if text.startswith('\\\\?\\UNC\\'):
        return Path('\\\\' + text[8:])
    return Path(text[4:] if text.startswith('\\\\?\\') else text)


def canonical(value, directory=False):
    require(type(value) is str and bool(value) and '\x00' not in value)
    value.encode('utf-8', 'strict')
    path = ordinary(value)
    require(path.is_absolute() and path == Path(os.path.normpath(str(path))))
    for part in (path, *path.parents):
        observed = os.lstat(native(part))
        require(not stat.S_ISLNK(observed.st_mode) and
                not (getattr(observed, 'st_file_attributes', 0) & 0x400))
    observed = os.stat(native(path), follow_symlinks=False)
    require(stat.S_ISDIR(observed.st_mode) if directory else stat.S_ISREG(observed.st_mode))
    require(ordinary(os.path.realpath(native(path), strict=True)) == path)
    return path


def read_bytes(path, limit):
    with open(native(path), 'rb') as stream:
        raw = stream.read(limit + 1)
    require(len(raw) <= limit)
    return raw


def file_ref(path):
    path = canonical(str(path))
    digest, size = hashlib.sha256(), 0
    with open(native(path), 'rb') as stream:
        for block in iter(lambda: stream.read(1_048_576), b''):
            digest.update(block)
            size += len(block)
    canonical(str(path))
    return {'path': str(path), 'bytes': size, 'sha256': digest.hexdigest()}


def save(path, value):
    with open(native(path), 'x', encoding='utf-8', newline='\n') as stream:
        json.dump(value, stream, ensure_ascii=False, indent=2)
        stream.write('\n')
        stream.flush()
        os.fsync(stream.fileno())


def parse_json(raw):
    def pairs(items):
        result = {}
        for key, value in items:
            require(key not in result)
            result[key] = value
        return result
    def constant(_):
        raise Rejected()
    def integer(token):
        require(re.fullmatch(r'0|[1-9][0-9]*', token) is not None)
        return int(token)
    result = json.loads(raw.decode('utf-8', 'strict'), object_pairs_hook=pairs,
                        parse_constant=constant, parse_int=integer)
    def strings(value):
        if type(value) is str:
            value.encode('utf-8', 'strict')
        elif type(value) is dict:
            for key, child in value.items():
                strings(key)
                strings(child)
        elif type(value) is list:
            for child in value:
                strings(child)
    strings(result)
    return result


def exact(value, fields):
    require(type(value) is dict and set(value) == set(fields))
    return value


def declaration(raw):
    value = exact(parse_json(raw), DECLARATION_FIELDS)
    require(type(value['formatVersion']) is int and value['formatVersion'] == 1)
    require(type(value['expectedGeneration']) is int and 0 <= value['expectedGeneration'] < 9_223_372_036_854_775_807)
    for name in DECLARATION_FIELDS - {'formatVersion', 'expectedGeneration'}:
        require(type(value[name]) is str and bool(value[name]))
    endpoint = urlsplit(value['endpoint'])
    require(endpoint.scheme == 'http' and endpoint.hostname == '127.0.0.1' and
            endpoint.port is not None and 1 <= endpoint.port <= 65535 and
            endpoint.netloc == '127.0.0.1:' + str(endpoint.port) and endpoint.path in ('', '/') and
            value['endpoint'] == 'http://127.0.0.1:' + str(endpoint.port) + endpoint.path and
            '?' not in value['endpoint'] and '#' not in value['endpoint'] and endpoint.username is None)
    require(re.fullmatch(r'[A-Za-z0-9_.-]{3,255}', value['table']) is not None)
    require(re.fullmatch(r'synthetic[A-Za-z0-9._-]{0,64}#config#v1', value['namespace']) is not None)
    require(re.fullmatch(r'[A-Za-z0-9][A-Za-z0-9._-]{0,127}', value['operationId']) is not None)
    require(all(DIGEST.fullmatch(value[name]) for name in ('artifactSha256', 'schemaSha256')))
    require(all(COMMIT.fullmatch(value[name]) for name in ('sourceCommit', 'schemaCommit')))
    require(re.fullmatch(r'[A-Za-z0-9._/-]+', value['sourcePath']) is not None and
            all(part not in ('', '.', '..') for part in value['sourcePath'].split('/')))
    canonical(value['artifactDirectory'], directory=True)
    return value


class OwnedJob:
    """Contain one selected suspended child and all its descendants; no PID adoption."""
    class Limits(ctypes.Structure):
        _fields_ = [('process', ctypes.c_int64), ('job', ctypes.c_int64), ('flags', wintypes.DWORD),
                    ('minimum', ctypes.c_size_t), ('maximum', ctypes.c_size_t),
                    ('activeLimit', wintypes.DWORD), ('affinity', ctypes.c_size_t),
                    ('priority', wintypes.DWORD), ('scheduling', wintypes.DWORD)]
    class Io(ctypes.Structure):
        _fields_ = [(name, ctypes.c_uint64) for name in ('readOps', 'writeOps', 'otherOps', 'readBytes', 'writeBytes', 'otherBytes')]
    class Accounting(ctypes.Structure):
        _fields_ = [(name, ctypes.c_int64) for name in ('user', 'kernel', 'periodUser', 'periodKernel')] + [
            (name, wintypes.DWORD) for name in ('faults', 'total', 'active', 'terminated')]

    def __init__(self):
        self.resume_deadline = None
        require(os.name == 'nt', 'RELEASE_UNAVAILABLE', 4)
        class Extended(ctypes.Structure):
            _fields_ = [('limits', OwnedJob.Limits), ('io', OwnedJob.Io),
                        ('processMemory', ctypes.c_size_t), ('jobMemory', ctypes.c_size_t),
                        ('peakProcessMemory', ctypes.c_size_t), ('peakJobMemory', ctypes.c_size_t)]
        self.kernel = ctypes.WinDLL('kernel32', use_last_error=True)
        self.kernel.CreateJobObjectW.argtypes = [ctypes.c_void_p, wintypes.LPCWSTR]
        self.kernel.CreateJobObjectW.restype = wintypes.HANDLE
        for name, args in (
            ('SetInformationJobObject', [wintypes.HANDLE, ctypes.c_int, ctypes.c_void_p, wintypes.DWORD]),
            ('AssignProcessToJobObject', [wintypes.HANDLE, wintypes.HANDLE]),
            ('TerminateJobObject', [wintypes.HANDLE, wintypes.UINT]),
            ('QueryInformationJobObject', [wintypes.HANDLE, ctypes.c_int, ctypes.c_void_p, wintypes.DWORD, ctypes.c_void_p]),
            ('CloseHandle', [wintypes.HANDLE])):
            function = getattr(self.kernel, name)
            function.argtypes, function.restype = args, wintypes.BOOL
        self.handle = self.kernel.CreateJobObjectW(None, None)
        require(bool(self.handle), 'RELEASE_UNAVAILABLE', 4)
        limits = Extended()
        limits.limits.flags = 0x2000  # JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE
        if not self.kernel.SetInformationJobObject(self.handle, 9, ctypes.byref(limits), ctypes.sizeof(limits)):
            self.close()
            raise Rejected('RELEASE_UNAVAILABLE', 4)

    def attach_and_resume(self, process, activation=False):
        global _activation_may_have_run
        handle = wintypes.HANDLE(int(process._handle))  # Exact owned Popen handle, never reopened by PID.
        require(bool(self.kernel.AssignProcessToJobObject(self.handle, handle)), 'RELEASE_UNAVAILABLE', 4)
        resume = ctypes.WinDLL('ntdll').NtResumeProcess
        resume.argtypes, resume.restype = [wintypes.HANDLE], ctypes.c_long
        require(self.resume_deadline is None or time.monotonic() < self.resume_deadline,
                'RELEASE_UNAVAILABLE', 4)
        if activation:
            _activation_may_have_run = True
        require(resume(handle) == 0, 'RELEASE_UNAVAILABLE', 4)

    def active(self):
        value = self.Accounting()
        require(bool(self.kernel.QueryInformationJobObject(self.handle, 1, ctypes.byref(value), ctypes.sizeof(value), None)),
                'RELEASE_UNAVAILABLE', 4)
        return value.active

    def terminate(self):
        require(bool(self.kernel.TerminateJobObject(self.handle, 1)), 'RELEASE_UNAVAILABLE', 4)

    def close(self):
        if self.handle:
            self.kernel.CloseHandle(self.handle)
            self.handle = None


class Release:
    def __init__(self, inputs_file, declaration_file, evidence):
        self.evidence, self.inputs_file, self.declaration_file = evidence, inputs_file, declaration_file
        self.deadline = time.monotonic() + 180
        self.stages, self.tool_blobs, self.tool_copies = {}, {}, {}
        self.build_validated = self.verify_validated = False
        self.before = None
        self.failure_stage = 'inputs'
        input_bytes = read_bytes(inputs_file, MAX_JSON)
        self.expected_hashes = {inputs_file: hashlib.sha256(input_bytes).hexdigest()}
        self.inputs = exact(parse_json(input_bytes), INPUT_FIELDS)
        require(type(self.inputs['formatVersion']) is int and self.inputs['formatVersion'] == 1)
        self.executables = {}
        for name in ('python', 'uv', 'git', 'java'):
            selected = exact(self.inputs[name], {'path', 'sha256'})
            require(type(selected['sha256']) is str and DIGEST.fullmatch(selected['sha256']))
            path = canonical(selected['path'])
            require(file_ref(path)['sha256'] == selected['sha256'])
            self.executables[name] = path
            self.expected_hashes[path] = selected['sha256']
        require(ordinary(os.path.realpath(native(Path(sys.executable)), strict=True)) == self.executables['python'])
        require(self.executables['git'].name.lower() in ('git', 'git.exe'))
        require(type(self.inputs['toolCommit']) is str and COMMIT.fullmatch(self.inputs['toolCommit']))
        self.repositories = {key: canonical(self.inputs[key], directory=True)
                             for key in ('toolRepo', 'schemaRepo', 'configRepo')}
        self.classpath_file = canonical(self.inputs['classpathFile'])
        require(type(self.inputs['classpathSha256']) is str and DIGEST.fullmatch(self.inputs['classpathSha256']))
        require(file_ref(self.classpath_file)['sha256'] == self.inputs['classpathSha256'])
        classpath_bytes = read_bytes(self.classpath_file, MAX_ARTIFACT)
        require(hashlib.sha256(classpath_bytes).hexdigest() == self.inputs['classpathSha256'])
        self.expected_hashes[self.classpath_file] = self.inputs['classpathSha256']
        self.classpath = classpath_bytes.decode('utf-8', 'strict')
        if self.classpath.endswith('\n'):
            self.classpath = self.classpath[:-1]
        require(bool(self.classpath) and not any(c in self.classpath for c in ('\n', '\r', '\x00')))
        require(all(part and Path(part).is_absolute() for part in self.classpath.split(os.pathsep)))
        declaration_bytes = read_bytes(declaration_file, MAX_JSON)
        self.expected_hashes[declaration_file] = hashlib.sha256(declaration_bytes).hexdigest()
        self.declaration = declaration(declaration_bytes)
        self.artifact = Path(self.declaration['artifactDirectory']) / (self.declaration['artifactSha256'] + '.json')
        self.publication_required, self.envelope = False, None
        try:
            os.lstat(native(self.artifact))
        except FileNotFoundError:
            # Only the exact missing leaf is admitted; a missing/unsafe ancestor is not absence.
            canonical(str(self.artifact.parent), directory=True)
            self.publication_required = True
        else:
            # Preserve the existing-file validation order and rejection classifications.
            self.artifact = canonical(str(self.artifact))
            require(file_ref(self.artifact)['sha256'] == self.declaration['artifactSha256'])
            artifact_bytes = read_bytes(self.artifact, MAX_ARTIFACT)
            require(hashlib.sha256(artifact_bytes).hexdigest() == self.declaration['artifactSha256'])
            self.expected_hashes[self.artifact] = self.declaration['artifactSha256']
            self.envelope = parse_json(artifact_bytes)
            require(type(self.envelope) is dict)
        inherited = dict(os.environ)
        self.environment = {}
        for label in ('SystemRoot', 'WINDIR', 'USERPROFILE', 'LOCALAPPDATA', 'APPDATA'):
            names = [key for key in inherited if key.casefold() == label.casefold()]
            require(len(names) <= 1 and (label != 'SystemRoot' or len(names) == 1))
            if names:
                require(bool(inherited[names[0]]))
                self.environment[label] = inherited[names[0]]
        temporary = evidence / 'tmp'
        os.mkdir(native(temporary))
        self.environment.update(PATH=str(self.executables['git'].parent), TEMP=str(temporary), TMP=str(temporary),
            TMPDIR=str(temporary), AWS_EC2_METADATA_DISABLED='true', PYTHONNOUSERSITE='1',
            PYTHONDONTWRITEBYTECODE='1', PYTHONUTF8='1', PYTHONIOENCODING='utf-8',
            GIT_TERMINAL_PROMPT='0', GIT_CONFIG_NOSYSTEM='1', GIT_CONFIG_GLOBAL=os.devnull,
            GIT_CONFIG_SYSTEM=os.devnull, GIT_NO_LAZY_FETCH='1', UV_PROJECT_ENVIRONMENT=str(evidence / 'v'))

    def run(self, stage, argv, configured_timeout, java_arguments=None):
        self.failure_stage = stage
        directory = self.evidence / stage
        os.mkdir(native(directory))
        admitted = time.monotonic()
        remaining = self.deadline - admitted
        require(remaining > 0, 'RELEASE_UNAVAILABLE', 4)
        timeout = min(configured_timeout, remaining)
        stage_deadline = admitted + timeout
        argument_file = None
        if java_arguments is not None:
            require(stage == 'activation' and argv == [str(self.executables['java'])])
            argument_file = directory / 'a.txt'
            with open(native(argument_file), 'x', encoding='utf-8', newline='\n') as stream:
                for value in java_arguments:
                    stream.write('"' + value.replace('\\', '\\\\').replace('"', '\\"') + '"\n')
            argv = [*argv, '@' + native(argument_file)]
        command = {'schemaVersion': 1, 'stage': stage, 'argv': argv, 'cwd': str(self.evidence),
                   'configuredTimeoutSeconds': configured_timeout, 'timeoutSeconds': timeout}
        if argument_file is not None:
            command['argumentFile'] = file_ref(argument_file)
        save(directory / 'command.json', command)
        stdout, stderr = directory / 'stdout.log', directory / 'stderr.log'
        process, job, forced, timed_out, children, started = None, None, False, False, None, utc()
        cleanup_failed = False
        try:
            job = OwnedJob()
            job.resume_deadline = stage_deadline
            with open(native(stdout), 'xb') as output, open(native(stderr), 'xb') as error:
                timed_out = time.monotonic() >= stage_deadline
                require(not timed_out, 'RELEASE_UNAVAILABLE', 4)
                process = subprocess.Popen(argv, cwd=native(self.evidence), env=self.environment,
                    stdin=subprocess.DEVNULL, stdout=output, stderr=error, creationflags=0x00000004)
                # A suspended child cannot run activation after setup consumed its admitted budget.
                timed_out = time.monotonic() >= stage_deadline
                require(not timed_out, 'RELEASE_UNAVAILABLE', 4)
                try:
                    job.attach_and_resume(process, activation=stage == 'activation')
                except Rejected:
                    timed_out = time.monotonic() >= stage_deadline
                    raise
                try:
                    process.wait(timeout=max(0.0, stage_deadline - time.monotonic()))
                except subprocess.TimeoutExpired:
                    timed_out = True
                while not timed_out:
                    remaining = stage_deadline - time.monotonic()
                    if remaining <= 0:
                        timed_out = True
                        break
                    children = job.active()
                    remaining = stage_deadline - time.monotonic()
                    if remaining <= 0:
                        timed_out = True
                        break
                    if children == 0:
                        break
                    time.sleep(min(0.05, remaining))
                if timed_out:
                    forced = True
                    job.terminate()
                    process.wait(timeout=5)
                    end = time.monotonic() + 5
                    while job.active() != 0 and time.monotonic() < end:
                        time.sleep(0.05)
                children = job.active()
        finally:
            try:
                if process is not None and process.poll() is None:
                    forced = True
                    try:
                        if job is not None:
                            job.terminate()
                    finally:
                        process.kill()  # Only this retained suspended/started Popen handle.
                        process.wait(timeout=5)
            except Exception:
                cleanup_failed = True
            finally:
                if job is not None:
                    try:
                        children = job.active()
                    except Exception:
                        cleanup_failed, children = True, None
                    finally:
                        job.close()
            receipt = {'schemaVersion': 1, 'stage': stage, 'pid': None if process is None else process.pid,
                       'startedUtc': started, 'endedUtc': utc(), 'exitCode': None if process is None else process.poll(),
                       'timedOut': timed_out, 'forcedStop': forced, 'processAlive': process is not None and process.poll() is None,
                       'jobActiveProcesses': children, 'cleanupFailed': cleanup_failed,
                       'command': file_ref(directory / 'command.json')}
            for name, path in (('stdout', stdout), ('stderr', stderr)):
                if os.path.exists(native(path)):
                    receipt[name] = file_ref(path)
            save(directory / 'receipt.json', receipt)
            if stage in STAGE_LIMITS:
                self.stages[{'formal-build': 'formalBuild', 'formal-verify': 'formalVerify', 'activation': 'activation'}[stage]] = file_ref(directory / 'receipt.json')
        require(not timed_out and not forced and not cleanup_failed and children == 0 and process is not None,
                'RELEASE_UNAVAILABLE', 4)
        return process.returncode, stdout

    def git(self, label, *arguments):
        code, output = self.run(label, [str(self.executables['git']), '--no-replace-objects', '-C',
                                     str(self.repositories['toolRepo']), *arguments], 10)
        require(code == 0, 'ARTIFACT_REJECTED', 4)
        return read_bytes(output, MAX_ARTIFACT)

    def materialize(self):
        commit = self.inputs['toolCommit']
        require(self.git('g0', 'rev-parse', '--verify', commit + '^{commit}').decode('ascii').strip() == commit)
        project = self.evidence / 't'
        os.mkdir(native(project))
        for index, path in enumerate(TOOL_FILES, 1):
            record = self.git('g' + str(index) + 'a', 'ls-tree', '-l', '-z', '--full-tree', commit, '--', path)
            require(record.endswith(b'\0') and record.count(b'\0') == 1)
            metadata, observed_path = record[:-1].split(b'\t')
            mode, kind, object_id, size = metadata.split()
            require(mode in (b'100644', b'100755') and kind == b'blob' and observed_path.decode('ascii') == path
                    and 0 <= int(size) <= MAX_ARTIFACT)
            raw = self.git('g' + str(index) + 'b', 'cat-file', 'blob', object_id.decode('ascii'))
            require(len(raw) == int(size))
            algorithm = hashlib.sha1 if len(object_id) == 40 else hashlib.sha256
            require(algorithm(b'blob ' + str(len(raw)).encode('ascii') + b'\0' + raw).hexdigest() == object_id.decode('ascii'))
            target = project / Path(path).name
            with open(native(target), 'xb') as stream:
                stream.write(raw)
                stream.flush()
                os.fsync(stream.fileno())
            self.tool_blobs[path], self.tool_copies[path] = object_id.decode('ascii'), target
            self.expected_hashes[target] = hashlib.sha256(raw).hexdigest()
        save(self.evidence / 'source-materialization.json', {'toolCommit': commit, 'toolBlobs': self.tool_blobs,
             'files': {name: file_ref(path) for name, path in self.tool_copies.items()}})
        return project

    def snapshot(self):
        paths = {'inputs': self.inputs_file, 'declaration': self.declaration_file, 'classpath': self.classpath_file,
                 'artifact': self.artifact, 'wrapper': canonical(str(Path(__file__)))}
        paths.update(self.executables)
        paths.update(self.tool_copies)
        files = {key: file_ref(path) for key, path in paths.items()}
        for path, expected in self.expected_hashes.items():
            require(file_ref(path)['sha256'] == expected, 'RELEASE_UNAVAILABLE', 4)
        return {'schemaVersion': 1, 'toolCommit': self.inputs['toolCommit'], 'toolBlobs': self.tool_blobs, 'files': files}

    def formal_result(self, output, artifact=None, envelope=None):
        artifact = self.artifact if artifact is None else artifact
        envelope = self.envelope if envelope is None else envelope
        value = exact(parse_json(read_bytes(output, MAX_JSON)), {'artifact', 'sha256', 'schemaSha256', 'source', 'schema'})
        d = self.declaration
        require(canonical(value['artifact']) == artifact and value['sha256'] == d['artifactSha256'] and
                value['schemaSha256'] == d['schemaSha256'], 'ARTIFACT_REJECTED', 4)
        source, schema = exact(value['source'], {'commit', 'path', 'sha256'}), exact(value['schema'], {'commit', 'path', 'definition', 'sha256'})
        require(source == envelope.get('source') and schema == envelope.get('schema') and
                source['commit'] == d['sourceCommit'] and source['path'] == d['sourcePath'] and
                type(source['sha256']) is str and DIGEST.fullmatch(source['sha256']) and
                schema == {'commit': d['schemaCommit'], 'path': 'dtos/runtime_config.yaml',
                           'definition': 'RuntimeConfigResponseDTO', 'sha256': d['schemaSha256']}, 'ARTIFACT_REJECTED', 4)

    def publication_snapshot(self):
        # Publication chronology is separate from the unchanged thirteen-file normal snapshot.
        paths = {'inputs': self.inputs_file, 'declaration': self.declaration_file,
                 'classpath': self.classpath_file, 'wrapper': canonical(str(Path(__file__)))}
        paths.update(self.executables)
        paths.update(self.tool_copies)
        files = {key: file_ref(path) for key, path in paths.items()}
        require(len(files) == 12, 'RELEASE_UNAVAILABLE', 4)
        for path, expected in self.expected_hashes.items():
            require(file_ref(path)['sha256'] == expected, 'RELEASE_UNAVAILABLE', 4)
        return {'schemaVersion': 1, 'toolCommit': self.inputs['toolCommit'], 'toolBlobs': self.tool_blobs, 'files': files}

    def publish(self, project):
        self.failure_stage = 'publication'
        before, after, candidate, candidate_ref, target_ref = None, None, None, None, None
        candidate_bytes, envelope, link_result, fsynced, link_completed = None, None, None, None, None
        build_validated, verify_validated, published, stable = False, False, False, False
        publication_may_have_occurred = False
        started = utc()
        try:
            before = self.publication_snapshot()
            save(self.evidence / 'publication-inputs-before.json', before)
            parent = canonical(str(self.artifact.parent), directory=True)
            private = canonical(str(ordinary(tempfile.mkdtemp(prefix='.p-', dir=native(parent)))), directory=True)
            candidate = private / self.artifact.name
            d = self.declaration
            common = [str(self.executables['uv']), 'run', '--frozen', '--offline', '--no-env-file', '--no-config',
                      '--no-python-downloads', '--no-managed-python', '--no-build', '--project', native(project),
                      '--python', str(self.executables['python']), 'python', native(project / 'config_artifact.py')]
            code, output = self.run('publication-build', common + ['build', '--config-repo', str(self.repositories['configRepo']),
                '--config-commit', d['sourceCommit'], '--config-path', d['sourcePath'], '--schema-repo', str(self.repositories['schemaRepo']),
                '--schema-commit', d['schemaCommit'], '--output-dir', native(private)], 30)
            require(code == 0, 'ARTIFACT_REJECTED', 4)
            candidate = canonical(str(candidate))
            candidate_bytes = read_bytes(candidate, MAX_ARTIFACT)
            require(hashlib.sha256(candidate_bytes).hexdigest() == d['artifactSha256'], 'ARTIFACT_REJECTED', 4)
            envelope = exact(parse_json(candidate_bytes), {'formatVersion', 'source', 'schema', 'configurationBase64'})
            require(type(envelope['formatVersion']) is int and envelope['formatVersion'] == 1 and
                    type(envelope['configurationBase64']) is str, 'ARTIFACT_REJECTED', 4)
            self.formal_result(output, candidate, envelope)
            candidate_ref = file_ref(candidate)
            build_validated = True
            require(self.publication_snapshot() == before, 'RELEASE_UNAVAILABLE', 4)
            code, output = self.run('publication-verify', common + ['verify', '--artifact', native(candidate),
                '--expected-sha256', d['artifactSha256'], '--expected-schema-sha256', d['schemaSha256'],
                '--config-repo', str(self.repositories['configRepo']), '--schema-repo', str(self.repositories['schemaRepo'])], 30)
            require(code == 0, 'ARTIFACT_REJECTED', 4)
            self.formal_result(output, candidate, envelope)
            require(file_ref(candidate) == candidate_ref and read_bytes(candidate, MAX_ARTIFACT) == candidate_bytes,
                    'ARTIFACT_REJECTED', 4)
            verify_validated = True
            require(self.publication_snapshot() == before, 'RELEASE_UNAVAILABLE', 4)
            self.failure_stage = 'publication'
            canonical(str(parent), directory=True)
            canonical(str(private), directory=True)
            canonical(str(candidate))
            # Open without truncation and flush the same complete file before exposing any final name.
            with open(native(candidate), 'r+b', buffering=0) as stream:
                observed = os.fstat(stream.fileno())
                require(stat.S_ISREG(observed.st_mode) and observed.st_size == len(candidate_bytes) and
                        stream.read(MAX_ARTIFACT + 1) == candidate_bytes, 'ARTIFACT_REJECTED', 4)
                stream.flush()
                os.fsync(stream.fileno())
                require(os.path.samestat(observed, os.stat(native(candidate), follow_symlinks=False)),
                        'RELEASE_UNAVAILABLE', 4)
            fsynced = utc()
            canonical(str(parent), directory=True)
            canonical(str(candidate))
            require(file_ref(candidate) == candidate_ref, 'ARTIFACT_REJECTED', 4)
            # Once link creation is attempted, failure cannot prove that no final name appeared.
            publication_may_have_occurred = True
            try:
                # The only publication mutation: same-volume, exclusive, complete-file hard link.
                os.link(native(candidate), native(self.artifact), follow_symlinks=False)
                link_result = 'HARD_LINK_CREATED'
            except FileExistsError:
                # A concurrent complete publisher may win; never replace or repair its target.
                link_result = 'EXISTING_TARGET_COLLISION'
            link_completed = utc()
            self.artifact = canonical(str(self.artifact))
            target_bytes = read_bytes(self.artifact, MAX_ARTIFACT)
            require(target_bytes == candidate_bytes and hashlib.sha256(target_bytes).hexdigest() == d['artifactSha256'],
                    'ARTIFACT_REJECTED', 4)
            target_ref = file_ref(self.artifact)
            require(target_ref['sha256'] == d['artifactSha256'], 'ARTIFACT_REJECTED', 4)
            if link_result == 'HARD_LINK_CREATED':
                require(os.path.samestat(os.stat(native(candidate), follow_symlinks=False),
                                         os.stat(native(self.artifact), follow_symlinks=False)), 'RELEASE_UNAVAILABLE', 4)
            published = True
        finally:
            try:
                after = self.publication_snapshot()
                save(self.evidence / 'publication-inputs-after.json', after)
                stable = before is not None and after == before
            finally:
                stages = {name: file_ref(self.evidence / stage / 'receipt.json')
                          for name, stage in (('build', 'publication-build'), ('verify', 'publication-verify'))
                          if os.path.isfile(native(self.evidence / stage / 'receipt.json'))}
                save(self.evidence / 'publication-receipt.json', {
                    'schemaVersion': 1, 'outcome': ('PUBLISHED' if published and stable else
                        'PUBLICATION_UNCONFIRMED' if publication_may_have_occurred else 'NOT_PUBLISHED'),
                    'publicationMayHaveOccurred': publication_may_have_occurred,
                    'startedUtc': started, 'endedUtc': utc(), 'missingAtAdmission': True,
                    'candidate': candidate_ref, 'target': target_ref, 'candidateFsyncedUtc': fsynced,
                    'publicationLinkCompletedUtc': link_completed,
                    'linkResult': link_result, 'buildValidated': build_validated, 'verifyValidated': verify_validated,
                    'inputsStable': stable, 'stages': stages,
                    'inputsBefore': file_ref(self.evidence / 'publication-inputs-before.json') if before is not None else None,
                    'inputsAfter': file_ref(self.evidence / 'publication-inputs-after.json') if after is not None else None,
                    'qualification': 'IMMUTABLE_LOCAL_FILE_PUBLICATION_NOT_AN_ACTIVATION_ACKNOWLEDGEMENT',
                })
            require(stable, 'RELEASE_UNAVAILABLE', 4)
        self.expected_hashes[self.artifact] = self.declaration['artifactSha256']
        self.envelope = envelope

    def execute(self):
        project = self.materialize()
        if self.publication_required:
            self.publish(project)
        self.before = self.snapshot()
        save(self.evidence / 'inputs-before.json', self.before)
        d = self.declaration
        common = [str(self.executables['uv']), 'run', '--frozen', '--offline', '--no-env-file', '--no-config',
                  '--no-python-downloads', '--no-managed-python', '--no-build', '--project', native(project),
                  '--python', str(self.executables['python']), 'python', native(project / 'config_artifact.py')]
        code, output = self.run('formal-build', common + ['build', '--config-repo', str(self.repositories['configRepo']),
            '--config-commit', d['sourceCommit'], '--config-path', d['sourcePath'], '--schema-repo', str(self.repositories['schemaRepo']),
            '--schema-commit', d['schemaCommit'], '--output-dir', native(Path(d['artifactDirectory']))], 30)
        require(code == 0, 'ARTIFACT_REJECTED', 4)
        self.formal_result(output)
        self.build_validated = True
        require(self.snapshot() == self.before, 'RELEASE_UNAVAILABLE', 4)
        code, output = self.run('formal-verify', common + ['verify', '--artifact', native(self.artifact),
            '--expected-sha256', d['artifactSha256'], '--expected-schema-sha256', d['schemaSha256'],
            '--config-repo', str(self.repositories['configRepo']), '--schema-repo', str(self.repositories['schemaRepo'])], 30)
        require(code == 0, 'ARTIFACT_REJECTED', 4)
        self.formal_result(output)
        self.verify_validated = True
        require(self.snapshot() == self.before, 'RELEASE_UNAVAILABLE', 4)
        # Only verified formal inputs reach this single activation attempt.
        arguments = ['-Djava.io.tmpdir=' + str(self.evidence / 'tmp'), '-cp', self.classpath, MAIN,
                     'activate', '--synthetic-local-only', '--declaration-file', str(self.declaration_file)]
        code, output = self.run('activation', [str(self.executables['java'])], 25, arguments)
        raw = read_bytes(output, MAX_JSON)
        require(raw.endswith(b'\n') and len([line for line in raw.splitlines() if line.strip()]) == 1, 'RELEASE_UNAVAILABLE', 4)
        value = parse_json(raw)
        if code == 0:
            exact(value, {'outcome', 'operationId', 'generation', 'activeGeneration', 'replayed'})
            require(value['outcome'] == 'CONFIRMED' and value['operationId'] == d['operationId'] and
                    type(value['generation']) is int and value['generation'] == d['expectedGeneration'] + 1 and
                    type(value['activeGeneration']) is int and value['generation'] <= value['activeGeneration'] <= 9_223_372_036_854_775_807 and
                    type(value['replayed']) is bool, 'RELEASE_UNAVAILABLE', 4)
        else:
            exact(value, {'outcome'})
            allowed = {2: {'UNCONFIRMED'}, 3: {'OPERATION_CONFLICT'},
                       4: {'RELEASE_UNAVAILABLE'}, 64: {'INVALID_COMMAND'}}
            require(value['outcome'] in allowed.get(code, set()),
                    'RELEASE_UNAVAILABLE', 4)
        return code, value, raw


def main(arguments):
    global _activation_may_have_run
    _activation_may_have_run = False
    release, evidence, outcome, code, raw = None, None, 'INVALID_COMMAND', 64, None
    evidence_created = False
    try:
        require(arguments and arguments[0] == 'release-synthetic')
        options, index = {}, 1
        while index < len(arguments):
            key = arguments[index]
            index += 1
            require(key in {'--synthetic-local-only', '--inputs-file', '--declaration-file', '--evidence-directory'} and key not in options)
            if key == '--synthetic-local-only':
                options[key] = True
            else:
                require(index < len(arguments))
                options[key] = arguments[index]
                index += 1
        require(set(options) == {'--synthetic-local-only', '--inputs-file', '--declaration-file', '--evidence-directory'})
        inputs_file, declaration_file = canonical(options['--inputs-file']), canonical(options['--declaration-file'])
        evidence = ordinary(options['--evidence-directory'])
        require(evidence.is_absolute() and evidence == Path(os.path.normpath(str(evidence))))
        canonical(str(evidence.parent), directory=True)
        try:
            os.mkdir(native(evidence))  # Exclusive; existing directories are never adopted or overwritten.
        except FileExistsError:
            raise Rejected() from None
        evidence_created = True
        evidence = canonical(str(evidence), directory=True)
        release = Release(inputs_file, declaration_file, evidence)
        code, value, raw = release.execute()
        outcome = value['outcome']
    except Rejected as error:
        outcome, code = error.outcome, error.code
    except (ValueError, TypeError, UnicodeError, OverflowError):
        outcome, code = 'INVALID_COMMAND', 64
    except Exception:
        outcome, code = 'RELEASE_UNAVAILABLE', 4
    finally:
        if _activation_may_have_run and raw is None:
            outcome, code = 'UNCONFIRMED', 2
        if evidence is not None and release is not None:
            after, stable = None, False
            try:
                after = release.snapshot()
                save(evidence / 'inputs-after.json', after)
                stable = release.before is not None and after == release.before
            except Exception:
                pass
            if not stable:
                outcome, code, raw = (('UNCONFIRMED', 2, None) if _activation_may_have_run
                                      else ('RELEASE_UNAVAILABLE', 4, None))
            receipt = {'schemaVersion': 1, 'outcome': outcome, 'exitCode': code, 'inputsStable': stable,
                       'formalBuildValidated': release.build_validated, 'formalVerifyValidated': release.verify_validated,
                       'stages': release.stages,
                       'inputsBefore': file_ref(evidence / 'inputs-before.json') if release.before is not None else None,
                       'inputsAfter': file_ref(evidence / 'inputs-after.json') if after is not None else None}
            if raw is None:
                receipt['failureStage'] = release.failure_stage
            save(evidence / 'receipt.json', receipt)
        elif evidence_created:
            save(evidence / 'receipt.json', {'schemaVersion': 1, 'outcome': outcome, 'exitCode': code,
                'inputsStable': False, 'formalBuildValidated': False, 'formalVerifyValidated': False,
                'stages': {}, 'inputsBefore': None, 'inputsAfter': None, 'failureStage': 'inputs'})
    sys.stdout.buffer.write(raw if raw is not None else (json.dumps({'outcome': outcome}, separators=(',', ':')) + '\n').encode('utf-8'))
    sys.stdout.buffer.flush()
    return code


if __name__ == '__main__':
    try:
        result = main(sys.argv[1:])
    except BaseException:
        # Receipt/output IO or interruption cannot turn a possible write into failure/4.
        result = 2 if _activation_may_have_run else 4
        fallback = 'UNCONFIRMED' if _activation_may_have_run else 'RELEASE_UNAVAILABLE'
        try:
            sys.stdout.buffer.write((json.dumps({'outcome': fallback}, separators=(',', ':')) + '\n').encode('utf-8'))
            sys.stdout.buffer.flush()
        except BaseException:
            # Stdout itself is unavailable; retain the conservative process exit code.
            os._exit(result)
    raise SystemExit(result)
