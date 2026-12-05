"""Private Windows TEST transport. No project imports, PID adoption, shell, SDK or cloud use."""
import argparse
import ctypes
from ctypes import wintypes
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import re
import stat
import subprocess
import sys
import time

CONTROLLER = 'R5_PRIVATE_CONFIG_TEST_JOB_TRANSPORT_V1'
CAP_SECONDS = 240
CREATE_SUSPENDED = 0x00000004
CREATE_UNICODE_ENVIRONMENT = 0x00000400
EXTENDED_STARTUPINFO_PRESENT = 0x00080000
CREATE_NO_WINDOW = 0x08000000
PROC_THREAD_ATTRIBUTE_HANDLE_LIST = 0x00020002
PROC_THREAD_ATTRIBUTE_JOB_LIST = 0x0002000D
JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE = 0x00002000
WAIT_OBJECT_0, WAIT_TIMEOUT = 0, 258
ALLOWED_ENV = {'SystemRoot', 'WINDIR', 'USERPROFILE', 'LOCALAPPDATA', 'APPDATA', 'TEMP', 'TMP', 'TMPDIR'}


def need(condition, message):
    if not condition:
        raise RuntimeError(message)


def utc():
    return datetime.now(timezone.utc).isoformat()


def ordinary(value):
    value = str(value)
    if value.startswith('\\\\?\\UNC\\'):
        value = '\\\\' + value[8:]
    elif value.startswith('\\\\?\\'):
        value = value[4:]
    path = Path(value)
    need(path.is_absolute() and '..' not in path.parts, 'Explicit absolute non-traversing path required')
    return Path(os.path.abspath(value))


def native(value):
    text = str(ordinary(value))
    return '\\\\?\\UNC\\' + text[2:] if text.startswith('\\\\') else '\\\\?\\' + text


def checked_stat(path):
    path = ordinary(path)
    for ancestor in (*reversed(path.parents), path):
        observed = os.lstat(native(ancestor))
        need(not (getattr(observed, 'st_file_attributes', 0) & 0x400), 'Reparse entry refused')
    return os.stat(native(path), follow_symlinks=False)


def reference(path):
    path = ordinary(path)
    observed = checked_stat(path)
    need(stat.S_ISREG(observed.st_mode), 'Regular pinned evidence required')
    with open(native(path), 'rb') as source:
        digest = hashlib.file_digest(source, 'sha256').hexdigest()
    need(checked_stat(path).st_size == observed.st_size, 'Evidence changed during hashing')
    return {'path': str(path), 'bytes': observed.st_size, 'sha256': digest}


def exact_reference(value):
    need(type(value) is dict and set(value) == {'path', 'bytes', 'sha256'}, 'Exact complete file reference required')
    need(type(value['bytes']) is int and value['bytes'] >= 0 and re.fullmatch('[0-9a-f]{64}', value['sha256']), 'Invalid file reference')
    need(reference(value['path']) == value, 'Pinned current file bytes differ')
    return ordinary(value['path'])


def read_object(path):
    need(reference(path)['bytes'] <= 65536, 'Private command JSON exceeds bound')
    def pairs(items):
        result = {}
        for key, value in items:
            need(key not in result, 'Duplicate private command field')
            result[key] = value
        return result
    with open(native(path), 'rb') as source:
        value = json.load(source, object_pairs_hook=pairs,
            parse_constant=lambda text: (_ for _ in ()).throw(ValueError(text)))
    need(type(value) is dict, 'Private command must be an object')
    return value


def save(path, value):
    with open(native(path), 'x', encoding='utf-8', newline='\n') as output:
        output.write(json.dumps(value, ensure_ascii=True, separators=(',', ':')) + '\n')
        output.flush()
        os.fsync(output.fileno())


def utc_epoch_nanoseconds(value):
    need(type(value) is str, 'Explicit UTC timestamp required')
    match = re.fullmatch(r'([0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2})(?:\.([0-9]{1,9}))?(?:Z|\+00:00)', value)
    need(match is not None, 'Explicit UTC timestamp precision invalid')
    whole = datetime.fromisoformat(match.group(1) + '+00:00')
    delta = whole - datetime(1970, 1, 1, tzinfo=timezone.utc)
    return (delta.days * 86400 + delta.seconds) * 1_000_000_000 + int((match.group(2) or '').ljust(9, '0'))


class Security(ctypes.Structure):
    _fields_ = [('length', wintypes.DWORD), ('descriptor', ctypes.c_void_p), ('inherit', wintypes.BOOL)]


class Startup(ctypes.Structure):
    _fields_ = [('cb', wintypes.DWORD), ('reserved', wintypes.LPWSTR), ('desktop', wintypes.LPWSTR), ('title', wintypes.LPWSTR),
                ('x', wintypes.DWORD), ('y', wintypes.DWORD), ('xSize', wintypes.DWORD), ('ySize', wintypes.DWORD),
                ('xChars', wintypes.DWORD), ('yChars', wintypes.DWORD), ('fill', wintypes.DWORD), ('flags', wintypes.DWORD),
                ('show', wintypes.WORD), ('reservedBytes', wintypes.WORD), ('reservedData', ctypes.POINTER(wintypes.BYTE)),
                ('stdin', wintypes.HANDLE), ('stdout', wintypes.HANDLE), ('stderr', wintypes.HANDLE)]


class StartupExtended(ctypes.Structure):
    _fields_ = [('startup', Startup), ('attributes', ctypes.c_void_p)]


class ProcessInformation(ctypes.Structure):
    _fields_ = [('process', wintypes.HANDLE), ('thread', wintypes.HANDLE), ('pid', wintypes.DWORD), ('tid', wintypes.DWORD)]


class Limits(ctypes.Structure):
    _fields_ = [('process', ctypes.c_int64), ('job', ctypes.c_int64), ('flags', wintypes.DWORD),
                ('minimum', ctypes.c_size_t), ('maximum', ctypes.c_size_t), ('activeLimit', wintypes.DWORD),
                ('affinity', ctypes.c_size_t), ('priority', wintypes.DWORD), ('scheduling', wintypes.DWORD)]


class Io(ctypes.Structure):
    _fields_ = [(name, ctypes.c_uint64) for name in ('readOps', 'writeOps', 'otherOps', 'readBytes', 'writeBytes', 'otherBytes')]


class ExtendedLimits(ctypes.Structure):
    _fields_ = [('limits', Limits), ('io', Io), ('processMemory', ctypes.c_size_t), ('jobMemory', ctypes.c_size_t),
                ('peakProcessMemory', ctypes.c_size_t), ('peakJobMemory', ctypes.c_size_t)]


class Accounting(ctypes.Structure):
    _fields_ = [(name, ctypes.c_int64) for name in ('user', 'kernel', 'periodUser', 'periodKernel')] + [
        (name, wintypes.DWORD) for name in ('faults', 'total', 'active', 'terminated')]


class Api:
    def __init__(self):
        self.kernel = ctypes.WinDLL('kernel32', use_last_error=True)
        declarations = {
            'CreateJobObjectW': ([ctypes.c_void_p, wintypes.LPCWSTR], wintypes.HANDLE),
            'SetInformationJobObject': ([wintypes.HANDLE, ctypes.c_int, ctypes.c_void_p, wintypes.DWORD], wintypes.BOOL),
            'QueryInformationJobObject': ([wintypes.HANDLE, ctypes.c_int, ctypes.c_void_p, wintypes.DWORD, ctypes.c_void_p], wintypes.BOOL),
            'TerminateJobObject': ([wintypes.HANDLE, wintypes.UINT], wintypes.BOOL),
            'CloseHandle': ([wintypes.HANDLE], wintypes.BOOL),
            'GetHandleInformation': ([wintypes.HANDLE, ctypes.POINTER(wintypes.DWORD)], wintypes.BOOL),
            'CreateFileW': ([wintypes.LPCWSTR, wintypes.DWORD, wintypes.DWORD, ctypes.POINTER(Security), wintypes.DWORD, wintypes.DWORD, wintypes.HANDLE], wintypes.HANDLE),
            'InitializeProcThreadAttributeList': ([ctypes.c_void_p, wintypes.DWORD, wintypes.DWORD, ctypes.POINTER(ctypes.c_size_t)], wintypes.BOOL),
            'UpdateProcThreadAttribute': ([ctypes.c_void_p, wintypes.DWORD, ctypes.c_size_t, ctypes.c_void_p, ctypes.c_size_t, ctypes.c_void_p, ctypes.POINTER(ctypes.c_size_t)], wintypes.BOOL),
            'DeleteProcThreadAttributeList': ([ctypes.c_void_p], None),
            'CreateProcessW': ([wintypes.LPCWSTR, wintypes.LPWSTR, ctypes.c_void_p, ctypes.c_void_p, wintypes.BOOL, wintypes.DWORD,
                                ctypes.c_void_p, wintypes.LPCWSTR, ctypes.POINTER(Startup), ctypes.POINTER(ProcessInformation)], wintypes.BOOL),
            'IsProcessInJob': ([wintypes.HANDLE, wintypes.HANDLE, ctypes.POINTER(wintypes.BOOL)], wintypes.BOOL),
            'GetProcessTimes': ([wintypes.HANDLE, ctypes.POINTER(wintypes.FILETIME), ctypes.POINTER(wintypes.FILETIME),
                                 ctypes.POINTER(wintypes.FILETIME), ctypes.POINTER(wintypes.FILETIME)], wintypes.BOOL),
            'ResumeThread': ([wintypes.HANDLE], wintypes.DWORD),
            'WaitForSingleObject': ([wintypes.HANDLE, wintypes.DWORD], wintypes.DWORD),
            'GetExitCodeProcess': ([wintypes.HANDLE, ctypes.POINTER(wintypes.DWORD)], wintypes.BOOL),
            'TerminateProcess': ([wintypes.HANDLE, wintypes.UINT], wintypes.BOOL),
        }
        for name, (arguments, result) in declarations.items():
            function = getattr(self.kernel, name)
            function.argtypes, function.restype = arguments, result

    def checked(self, name, *arguments):
        result = getattr(self.kernel, name)(*arguments)
        if not result:
            raise ctypes.WinError(ctypes.get_last_error())
        return result

    def active(self, job):
        value = Accounting()
        self.checked('QueryInformationJobObject', job, 1, ctypes.byref(value), ctypes.sizeof(value), None)
        return int(value.active)

    def exit_code(self, process):
        waited = self.kernel.WaitForSingleObject(process, 0)
        need(waited in {WAIT_OBJECT_0, WAIT_TIMEOUT}, 'Exact owned process wait failed')
        if waited == WAIT_TIMEOUT:
            return None
        value = wintypes.DWORD()
        self.checked('GetExitCodeProcess', process, ctypes.byref(value))
        return int(value.value)


def validate_command(path, evidence):
    value = read_object(path)
    keys = {'schemaVersion', 'role', 'argv', 'cwd', 'configuredTimeoutSeconds', 'admittedUtc', 'deadlineUtc',
            'remainingBudgetNanos', 'python', 'wrapper', 'controller', 'stdout', 'stderr', 'temporaryDirectory',
            'operatorEvidence', 'inputsFile', 'declarationFile', 'classpathFile', 'environmentKeys'}
    need(set(value) == keys and type(value['schemaVersion']) is int and value['schemaVersion'] == 1
         and value['role'] == 'WRAPPER_COMMAND_FOR_PRIVATE_TEST_JOB', 'Private command schema differs')
    need(type(value['configuredTimeoutSeconds']) is int and value['configuredTimeoutSeconds'] == CAP_SECONDS
         and type(value['remainingBudgetNanos']) is int and 0 < value['remainingBudgetNanos'] <= CAP_SECONDS * 1_000_000_000,
         'Original admitted remaining budget required')
    need(utc_epoch_nanoseconds(value['deadlineUtc']) - utc_epoch_nanoseconds(value['admittedUtc']) == CAP_SECONDS * 1_000_000_000,
         'Original admission/deadline interval changed')
    run = ordinary(value['cwd'])
    need(run == ordinary(path).parent and evidence == run / 'j' and ordinary(value['operatorEvidence']) == run / 'e'
         and ordinary(value['temporaryDirectory']) == run / 't', 'Private command escaped its selected run')
    need(stat.S_ISDIR(checked_stat(run).st_mode) and stat.S_ISDIR(checked_stat(evidence).st_mode), 'Existing owned run/evidence required')
    need(not list(os.scandir(native(evidence))), 'Private Job evidence must be exclusively empty before launch')
    python = exact_reference(value['python'])
    wrapper = exact_reference(value['wrapper'])
    controller = exact_reference(value['controller'])
    need(python == ordinary(sys.executable) and controller == ordinary(__file__)
         and controller.name == 'local-runtime-config-test-transport.py'
         and controller.parent == wrapper.parent and wrapper.name == 'release-local-runtime-config.py', 'Selected private controller/Python/wrapper origin differs')
    for name in ('inputsFile', 'declarationFile', 'classpathFile'):
        exact_reference(value[name])
    need(ordinary(value['inputsFile']['path']) == run / 'i.json' and ordinary(value['classpathFile']['path']) == run / 'c.txt', 'Selected run inputs differ')
    expected = [value['python']['path'], '-I', '-X', 'utf8', value['wrapper']['path'], 'release-synthetic', '--synthetic-local-only',
        '--inputs-file', value['inputsFile']['path'], '--declaration-file', value['declarationFile']['path'], '--evidence-directory', value['operatorEvidence']]
    need(value['argv'] == expected and all(type(item) is str and not any(c in item for c in '\x00\r\n') for item in expected), 'Literal wrapper argv differs')
    for name in ('stdout', 'stderr'):
        target = ordinary(value[name])
        need(target == run / (name + '.log') and reference(target)['bytes'] == 0, 'Only precreated empty wrapper streams accepted')
    names = value['environmentKeys']
    need(type(names) is list and names == sorted(names) and len(names) == len(set(names)) and set(names) <= ALLOWED_ENV
         and {'SystemRoot', 'WINDIR', 'TEMP', 'TMP', 'TMPDIR'} <= set(names), 'Explicit allowlisted environment keys required')
    inherited_names = {name.casefold(): name for name in os.environ}
    need(set(inherited_names) == {name.casefold() for name in names} and len(inherited_names) == len(os.environ),
         'Controller inherited unexpected/ambiguous environment keys')
    # Windows os.environ uppercases keys; compare case-insensitively but retain the selected outgoing spellings/values.
    environment = {name: os.environ[inherited_names[name.casefold()]] for name in names}
    for name in ('TEMP', 'TMP', 'TMPDIR'):
        need(ordinary(environment[name]) == run / 't', 'Owned temp environment differs')
    return value, environment


def execute(command_path, evidence, entered_ns):
    command, environment = validate_command(command_path, evidence)
    original_deadline_utc_ns = utc_epoch_nanoseconds(command['deadlineUtc'])
    deadline_ns = min(entered_ns + command['remainingBudgetNanos'], time.monotonic_ns() + original_deadline_utc_ns - time.time_ns())
    def remaining():
        return min(deadline_ns - time.monotonic_ns(), original_deadline_utc_ns - time.time_ns())
    def admitted():
        need(remaining() > 0, 'Original admitted transport budget expired')
    admitted()
    api = Api()
    job = None
    process = ProcessInformation()
    creation_succeeded = False
    standard_handles = []
    attributes_initialized = False
    attribute_buffer = None
    events = open(native(evidence / 'events.jsonl'), 'x', encoding='utf-8', newline='\n')
    record = {'schemaVersion': 1, 'role': 'PRIVATE_TEST_OUTER_JOB', 'controller': CONTROLLER,
        'controllerPid': os.getpid(), 'startedUtc': utc(), 'command': reference(command_path),
        'admittedUtc': command['admittedUtc'], 'deadlineUtc': command['deadlineUtc'],
        'configuredTimeoutSeconds': CAP_SECONDS, 'receivedRemainingBudgetNanos': command['remainingBudgetNanos'],
        'controllerDeadlineIsSecondaryToJavaOriginalBudget': True, 'wrapperArgv': command['argv'], 'wrapperCwd': command['cwd'],
        'wrapperPid': None, 'wrapperExitCode': None, 'wrapperProcessCreationFiletime100ns': None,
        'creationTimeJobListRequested': True, 'jobMembershipVerified': False, 'resumeAttempted': False,
        'resumeApiReturn': None, 'wrapperMayHaveRun': False, 'processAlive': None, 'jobActiveProcesses': None,
        'timedOut': False, 'forcedStop': False, 'cleanupFailed': False, 'jobHandleClosed': False,
        'processHandleClosed': False, 'threadHandleClosed': False, 'failureType': None, 'winerror': None,
        'targetPidAdoptionOrSignal': False, 'sampledPidDestruction': False}
    def event(kind, **values):
        events.write(json.dumps({'kind': kind, 'utc': utc(), 'monotonicNanos': time.monotonic_ns(), **values}, separators=(',', ':')) + '\n')
        events.flush()
        os.fsync(events.fileno())
    def cleanup_event(kind, **values):
        try:
            event(kind, **values)
        except Exception as failure:
            record['cleanupFailed'] = True
            record['eventWriteFailureType'] = type(failure).__name__
    save(evidence / 'command.json', {'schemaVersion': 1, 'role': 'ACTUAL_CREATE_PROCESS_COMMAND',
        'sourceCommand': reference(command_path), 'argv': command['argv'], 'cwd': command['cwd'],
        'environmentKeys': command['environmentKeys'], 'controller': command['controller'],
        'creationFlags': CREATE_SUSPENDED | CREATE_UNICODE_ENVIRONMENT | EXTENDED_STARTUPINFO_PRESENT | CREATE_NO_WINDOW,
        'jobAttribute': PROC_THREAD_ATTRIBUTE_JOB_LIST, 'handleAttribute': PROC_THREAD_ATTRIBUTE_HANDLE_LIST,
        'inheritedHandles': ['NUL_STDIN', 'WRAPPER_STDOUT', 'WRAPPER_STDERR'], 'jobHandleInherited': False})
    try:
        admitted()
        job = api.checked('CreateJobObjectW', None, None)
        limits = ExtendedLimits()
        limits.limits.flags = JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE
        api.checked('SetInformationJobObject', job, 9, ctypes.byref(limits), ctypes.sizeof(limits))
        flags = wintypes.DWORD()
        api.checked('GetHandleInformation', job, ctypes.byref(flags))
        need(not (flags.value & 1), 'Outer Job handle must not be inherited')
        event('OUTER_JOB_CREATED', killOnClose=True, inheritable=False)
        security = Security(ctypes.sizeof(Security), None, True)
        for filename, access in (('NUL', 0x80000000), (native(command['stdout']), 0x40000000), (native(command['stderr']), 0x40000000)):
            handle = api.kernel.CreateFileW(filename, access, 1, ctypes.byref(security), 3, 0x80, None)
            if not handle or handle == ctypes.c_void_p(-1).value:
                raise ctypes.WinError(ctypes.get_last_error())
            standard_handles.append(handle)
            api.checked('GetHandleInformation', handle, ctypes.byref(flags))
            need(flags.value & 1, 'Explicit inherited stream handle flag required')
        size = ctypes.c_size_t()
        first = api.kernel.InitializeProcThreadAttributeList(None, 2, 0, ctypes.byref(size))
        need(not first and ctypes.get_last_error() == 122 and 0 < size.value <= 65536, 'Attribute-list sizing failed')
        attribute_buffer = ctypes.create_string_buffer(size.value)
        api.checked('InitializeProcThreadAttributeList', attribute_buffer, 2, 0, ctypes.byref(size))
        attributes_initialized = True
        jobs = (wintypes.HANDLE * 1)(job)
        inherited = (wintypes.HANDLE * 3)(*standard_handles)
        api.checked('UpdateProcThreadAttribute', attribute_buffer, 0, PROC_THREAD_ATTRIBUTE_JOB_LIST,
                    jobs, ctypes.sizeof(jobs), None, None)
        api.checked('UpdateProcThreadAttribute', attribute_buffer, 0, PROC_THREAD_ATTRIBUTE_HANDLE_LIST,
                    inherited, ctypes.sizeof(inherited), None, None)
        startup = StartupExtended()
        startup.startup.cb = ctypes.sizeof(StartupExtended)
        startup.startup.flags = 0x100  # STARTF_USESTDHANDLES
        startup.startup.stdin, startup.startup.stdout, startup.startup.stderr = standard_handles
        startup.attributes = ctypes.cast(attribute_buffer, ctypes.c_void_p)
        command_line = subprocess.list2cmdline(command['argv'])
        need(len(command_line) + 1 <= 32767, 'Windows command line exceeds documented bound')
        line = ctypes.create_unicode_buffer(command_line)
        environment_text = '\0'.join(name + '=' + environment[name] for name in sorted(environment, key=str.casefold)) + '\0\0'
        environment_block = ctypes.create_unicode_buffer(environment_text, len(environment_text))
        event('CREATE_PROCESS_INTENT', suspended=True, jobAssignedAtCreation=True, inheritedHandleCount=3)
        admitted()
        api.checked('CreateProcessW', command['argv'][0], line, None, None, True,
                    CREATE_SUSPENDED | CREATE_UNICODE_ENVIRONMENT | EXTENDED_STARTUPINFO_PRESENT | CREATE_NO_WINDOW,
                    environment_block, command['cwd'], ctypes.byref(startup.startup), ctypes.byref(process))
        creation_succeeded = True
        record['wrapperPid'] = int(process.pid)
        member = wintypes.BOOL()
        api.checked('IsProcessInJob', process.process, job, ctypes.byref(member))
        need(bool(member.value), 'Creation-time outer Job membership not confirmed')
        record['jobMembershipVerified'] = True
        created, exited, kernel_time, user_time = (wintypes.FILETIME() for _ in range(4))
        api.checked('GetProcessTimes', process.process, ctypes.byref(created), ctypes.byref(exited), ctypes.byref(kernel_time), ctypes.byref(user_time))
        record['wrapperProcessCreationFiletime100ns'] = (int(created.dwHighDateTime) << 32) | int(created.dwLowDateTime)
        need(record['wrapperProcessCreationFiletime100ns'] > 0, 'Exact created wrapper time unavailable')
        event('SUSPENDED_WRAPPER_CONTAINED', pid=record['wrapperPid'], creationFiletime100ns=record['wrapperProcessCreationFiletime100ns'])
        admitted()
        record['resumeAttempted'] = True
        record['wrapperMayHaveRun'] = True  # Conservative before the actual resume call; never a no-effect claim.
        resumed = int(api.kernel.ResumeThread(process.thread))
        record['resumeApiReturn'] = resumed
        need(resumed == 1, 'Primary thread resume did not consume the one known suspend count')
        event('WRAPPER_RESUME_COMPLETED', pid=record['wrapperPid'], previousSuspendCount=resumed)
        api.checked('CloseHandle', process.thread)
        process.thread = None
        record['threadHandleClosed'] = True
        while True:
            admitted()
            status = int(api.kernel.WaitForSingleObject(process.process, min(50, max(1, (remaining() + 999999) // 1000000))))
            need(status in {WAIT_OBJECT_0, WAIT_TIMEOUT}, 'Owned wrapper wait failed')
            if status == WAIT_OBJECT_0:
                record['wrapperExitCode'] = api.exit_code(process.process)
                event('WRAPPER_EXIT_OBSERVED', pid=record['wrapperPid'], exitCode=record['wrapperExitCode'])
                break
        while True:
            admitted()
            record['jobActiveProcesses'] = api.active(job)
            if record['jobActiveProcesses'] == 0:
                event('OUTER_JOB_NORMALLY_DRAINED', activeProcesses=0)
                break
            time.sleep(min(0.05, remaining() / 1_000_000_000))
        record['processAlive'] = api.exit_code(process.process) is None
        need(record['processAlive'] is False and record['wrapperExitCode'] is not None, 'Actual wrapper exit missing')
        for name in ('python', 'wrapper', 'controller', 'inputsFile', 'declarationFile', 'classpathFile'):
            exact_reference(command[name])
        admitted()
    except Exception as failure:
        record.update(failureType=type(failure).__name__, winerror=getattr(failure, 'winerror', None),
                      timedOut=remaining() <= 0)
        cleanup_event('TRANSPORT_FAILURE', errorType=record['failureType'], winerror=record['winerror'], timedOut=record['timedOut'])
    finally:
        cleanup_deadline = time.monotonic_ns() + 5_000_000_000
        if attributes_initialized:
            api.kernel.DeleteProcThreadAttributeList(attribute_buffer)
        if job:
            try:
                record['jobActiveProcesses'] = api.active(job)
                if record['jobActiveProcesses'] != 0:
                    record['forcedStop'] = True
                    cleanup_event('OWNED_JOB_TERMINATION_INTENT', activeProcesses=record['jobActiveProcesses'])
                    api.checked('TerminateJobObject', job, 1)
                    cleanup_event('OWNED_JOB_TERMINATION_ACCEPTED')
                    while api.active(job) != 0 and time.monotonic_ns() < cleanup_deadline:
                        time.sleep(0.02)
                    record['jobActiveProcesses'] = api.active(job)
                    need(record['jobActiveProcesses'] == 0, 'Forced owned Job closure unconfirmed')
            except Exception as cleanup_failure:
                record['cleanupFailed'] = True
                record['cleanupFailureType'] = type(cleanup_failure).__name__
                # Last-handle close still contains this exact Job; an unknown close is never normal acceptance.
                record['forcedStop'] = True
            finally:
                # This remains independent of membership/query/logging failure. Authority is the exact successful create handle.
                if creation_succeeded:
                    try:
                        record['wrapperExitCode'] = api.exit_code(process.process)
                        record['processAlive'] = record['wrapperExitCode'] is None
                        if record['processAlive']:
                            record['forcedStop'] = True
                            cleanup_event('EXACT_CREATED_WRAPPER_TERMINATION_INTENT', pid=record['wrapperPid'])
                            api.checked('TerminateProcess', process.process, 1)
                            left = max(0, (cleanup_deadline - time.monotonic_ns()) // 1000000)
                            waited = api.kernel.WaitForSingleObject(process.process, left)
                            need(waited == WAIT_OBJECT_0, 'Exact created wrapper cleanup unconfirmed')
                            record['wrapperExitCode'] = api.exit_code(process.process)
                            record['processAlive'] = record['wrapperExitCode'] is None
                            cleanup_event('EXACT_CREATED_WRAPPER_TERMINATION_COMPLETED', pid=record['wrapperPid'], exitCode=record['wrapperExitCode'])
                    except Exception as process_cleanup_failure:
                        record['cleanupFailed'] = True
                        record['processCleanupFailureType'] = type(process_cleanup_failure).__name__
                closed = bool(api.kernel.CloseHandle(job))
                record['jobHandleClosed'] = closed
                record['cleanupFailed'] = record['cleanupFailed'] or not closed
        for name in ('thread', 'process'):
            handle = getattr(process, name)
            if creation_succeeded and handle:
                closed = bool(api.kernel.CloseHandle(handle))
                record[name + 'HandleClosed'] = closed
                record['cleanupFailed'] = record['cleanupFailed'] or not closed
        for handle in standard_handles:
            if not api.kernel.CloseHandle(handle):
                record['cleanupFailed'] = True
        cleanup_event('HANDLES_CLOSED', jobHandleClosed=record['jobHandleClosed'], processHandleClosed=record['processHandleClosed'],
              threadHandleClosed=record['threadHandleClosed'], cleanupFailed=record['cleanupFailed'])
        events.close()
        record['stdout'], record['stderr'] = (reference(command[name]) for name in ('stdout', 'stderr'))
        record['events'] = reference(evidence / 'events.jsonl')
        record['actualCreateCommand'] = reference(evidence / 'command.json')
        record['timedOut'] = record['timedOut'] or remaining() <= 0
        record['endedUtc'] = utc()
        normal = (record['failureType'] is None and record['wrapperExitCode'] is not None and record['processAlive'] is False
            and record['jobMembershipVerified'] is True and record['resumeApiReturn'] == 1 and record['jobActiveProcesses'] == 0
            and record['forcedStop'] is False and record['timedOut'] is False and record['cleanupFailed'] is False
            and record['jobHandleClosed'] and record['processHandleClosed'] and record['threadHandleClosed'])
        record['outcome'] = 'NORMAL' if normal else 'FAILED'
        save(evidence / 'job-receipt.json', record)
    return record


def main(argv=None):
    entered_ns = time.monotonic_ns()  # Counts controller-side parsing/validation; Java owns the earlier original deadline.
    need(os.name == 'nt' and ctypes.sizeof(ctypes.c_void_p) == 8, 'Pinned 64-bit Windows test transport required')
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--command-file', required=True)
    parser.add_argument('--evidence-directory', required=True)
    args = parser.parse_args(argv)
    command_path, evidence = ordinary(args.command_file), ordinary(args.evidence_directory)
    result = execute(command_path, evidence, entered_ns)
    print(json.dumps({'role': 'PRIVATE_TEST_JOB_CONTROLLER_RESULT', 'outcome': result['outcome'],
        'wrapperExitCode': result['wrapperExitCode'], 'jobReceipt': reference(evidence / 'job-receipt.json')}, separators=(',', ':')), flush=True)
    return 0 if result['outcome'] == 'NORMAL' else 125


if __name__ == '__main__':
    try:
        sys.exit(main())
    except Exception as failure:
        print('TEST_JOB_TRANSPORT_FAILED: ' + type(failure).__name__, file=sys.stderr, flush=True)
        sys.exit(125)
