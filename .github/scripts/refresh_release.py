# 替换现有发行附件时同步维护校验清单。白板完整版和轻量版需要来自同一构建。
from pathlib import Path
import zipfile
import hashlib
import json
import os
import subprocess

repo = os.environ['GITHUB_REPOSITORY']
tag = os.environ['RELEASE_TAG']
run = int(os.environ['BUILD_RUN_ID'])
root = Path('refresh-release-work')
stage = root / 'staged'
stage.mkdir(exist_ok=True)
stage_prefix = f'pending-{run}-'
backup_prefix = f'previous-{run}-'

def gh(*args):
    return subprocess.check_output(['gh',*args], text=True)

def api(path, *args):
    data = gh('api',f'repos/{repo}/{path}',*args)
    return json.loads(data) if data.strip() else None

def list_assets():
    results = api(f'releases/{release_id}/assets?per_page=100')
    return {item['name']:item for item in results}

def asset_endpoint(item):
    return f"releases/assets/{item['id']}"

def rename(item,name):
    reply = api(asset_endpoint(item),'--method','PATCH','-f',f'name={name}')
    assert reply['name']==name and reply['id']==item['id']

def delete(item):
    api(asset_endpoint(item),'--method','DELETE')

def verify(item, name):
    assert item['digest'] == ('sha256:'+digests[name]), name
    assert item['state'] == 'uploaded' and item['size'] == sizes[name], name

release = api(f'releases/tags/{tag}')
latest = api('releases/latest')
assert not release['immutable'] and not release['draft'] and release['id'] == latest['id']
release_id = release['id']
workflow = api(f'actions/runs/{run}')
assert workflow['path'] == '.github/workflows/package-all.yml'
assert workflow['head_branch'] == 'main' and workflow['conclusion'] == 'success'
commit = workflow['head_sha']
local = {path.name:path for path in (root/'release').iterdir()}
light = 'ClassBoard-Windows-Receiver-Light.zip'
with zipfile.ZipFile(local['ClassBoard-Windows-Receiver.zip']) as full, zipfile.ZipFile(local[light]) as small:
    assert full.testzip() is None and small.testzip() is None
    assert 'Voices/model.onnx' in full.namelist() and not any(n.startswith('Voices/') for n in small.namelist())
    for member in ('ClassBoard.exe', 'ClassBoard.VERSION'):
        assert full.read(member) == small.read(member)
assert set(local) == {
    light,
    'ClassBoard-Linux-Server.zip', 'ClassBoard-Windows-Receiver.zip',
    'ClassBoard-Windows-Teacher.zip', 'ClassBoardTeacher-ios.ipa', 'SHA256SUMS.txt',
}
digests = {name:hashlib.sha256(path.read_bytes()).hexdigest() for name,path in local.items()}
sizes = {name:path.stat().st_size for name,path in local.items()}
assert digests['SHA256SUMS.txt'] == os.environ['EXPECTED_MANIFEST_SHA256'], 'Build contents differ from the verified manifest'
entries = dict(line.split('  ', 1)[::-1] for line in local['SHA256SUMS.txt'].read_text().splitlines())
assert entries == {name:digest for name,digest in digests.items() if name != 'SHA256SUMS.txt'}
original = list_assets()
legacy = set(original) - set(local)
added = set(local) - set(original)
component = os.environ.get('REFRESH_COMPONENT', 'all')
assert component in ('all', 'receiver')
allowed_added = {light, 'ClassBoard-Windows-Receiver.zip', 'SHA256SUMS.txt'} if component == 'receiver' else set(local)
assert added <= allowed_added
assert legacy <= {'ClassBoard.exe', 'ClassBoardTeacher.exe'}
changed = {name for name in local if name in added or original[name]['digest'] != 'sha256:'+digests[name]}
assert changed or legacy
if component == 'receiver':
    assert changed <= {light,'ClassBoard-Windows-Receiver.zip', 'SHA256SUMS.txt'}
(root/'before.json').write_text(json.dumps(release,ensure_ascii=False,indent=2))
before = release['body'] or ''
if legacy:
    before = before.replace('。Windows 同时提供单独 EXE。', '。')
if light not in before:
    before += f'\n- 已安装白板可选 {light}，沿用已有语音资源。首次安装请使用完整版。\n'
heading = f"### {tag} 附件更新（构建 {run}）"
assert heading not in before
insert = (f"{heading}\n\n{os.environ['REFRESH_NOTES'].strip()}\n\n"
          f"本次替换附件的[源码提交](https://github.com/{repo}/commit/{commit})和 "
          f"[Actions 构建记录](https://github.com/{repo}/actions/runs/{run})。Git 标签保留首次发布时的源码。\n\n")
release_notes = root/'release-notes.md'
marker = '### 下载与安装'
release_notes.write_text(before.replace(marker,insert+marker,1) if marker in before else before.rstrip()+'\n\n'+insert)
ready = False
try:
    uploaded = {}
    staged_paths = []
    for name in sorted(changed):
        path = local[name]
        staged_path = stage/(stage_prefix+name)
        if not staged_path.exists():
            staged_path.hardlink_to(path)
        else:
            assert hashlib.sha256(staged_path.read_bytes()).hexdigest() == digests[name]
        staged_paths.append(staged_path)
    if staged_paths:
        print(gh('release','upload',tag,*staged_paths,'--repo',repo),flush=True)
    uploaded = list_assets()
    for name in local:
        if name not in added:
            assert uploaded[name]['id']==original[name]['id']
        if name in changed:
            verify(uploaded[stage_prefix+name],name)
    # Once all uploads are verified, switch the canonical names. Move the checksum last.
    for name in sorted(changed,key=lambda n:(n=='SHA256SUMS.txt',n)):
        if name not in added:
            rename(uploaded[name],backup_prefix+name)
        rename(uploaded[stage_prefix+name],name)
    for name in sorted(legacy):
        rename(uploaded[name],backup_prefix+name)
    switched = list_assets()
    for name in local:
        verify(switched[name],name)
    gh('release','edit',tag,'--notes-file',release_notes,'--repo',repo)
    ready = True
except Exception:
    current = list_assets()
    for name in added:
        if stage_prefix+name in uploaded and name in current and current[name]['id'] == uploaded[stage_prefix+name]['id']:
            delete(current[name])
    by_id = {item['id']:item for item in current.values()}
    for name in original:
        old = by_id[original[name]['id']]
        if old['name'] != name:
            if name in current:
                rename(current[name],stage_prefix+name)
            rename(old,name)
    current = list_assets()
    for name,item in current.items():
        if name.startswith(stage_prefix):
            delete(item)
    raise

if ready:
    for name,item in switched.items():
        if name.startswith(backup_prefix):
            delete(item)
final = list_assets()
assert set(final)==set(local)
for name in sorted(local):
    verify(final[name],name)
    print(f"{name}  {final[name]['digest']}")
