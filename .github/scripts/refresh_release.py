from pathlib import Path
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
assert len(local) == 8 and 'SHA256SUMS.txt' in local
digests = {name:hashlib.sha256(path.read_bytes()).hexdigest() for name,path in local.items()}
sizes = {name:path.stat().st_size for name,path in local.items()}
assert digests['SHA256SUMS.txt'] == os.environ['EXPECTED_MANIFEST_SHA256'], 'Build contents differ from the verified manifest'
entries = dict(line.split('  ', 1)[::-1] for line in local['SHA256SUMS.txt'].read_text().splitlines())
assert entries == {name:digest for name,digest in digests.items() if name != 'SHA256SUMS.txt'}
original = list_assets()
assert set(original) == set(local)
assert all(original[name]['digest'] != 'sha256:'+digests[name] for name in local)
(root/'before.json').write_text(json.dumps(release,ensure_ascii=False,indent=2))
before = release['body']
heading = f"### {tag} 附件更新（构建 {run}）"
assert heading not in before
insert = (f"{heading}\n\n{os.environ['REFRESH_NOTES'].strip()}\n\n"
          f"新版附件的[源码提交](https://github.com/{repo}/commit/{commit})和 "
          f"[Actions 构建记录](https://github.com/{repo}/actions/runs/{run})。Git 标签保留首次发布时的源码。\n\n")
release_notes = root/'release-notes.md'
marker = '### 下载与安装'
release_notes.write_text(before.replace(marker,insert+marker,1) if marker in before else before.rstrip()+'\n\n'+insert)
ready = False
try:
    staged_paths = []
    for name,path in local.items():
        staged_path = stage/(stage_prefix+name)
        if not staged_path.exists():
            staged_path.hardlink_to(path)
        else:
            assert hashlib.sha256(staged_path.read_bytes()).hexdigest() == digests[name]
        staged_paths.append(staged_path)
    print(gh('release','upload',tag,*staged_paths,'--repo',repo),flush=True)
    uploaded = list_assets()
    for name in local:
        assert uploaded[name]['id']==original[name]['id']
        verify(uploaded[stage_prefix+name],name)
    # Once all uploads are verified, switch the canonical names. Move the checksum last.
    for name in sorted(local,key=lambda n:(n=='SHA256SUMS.txt',n)):
        rename(uploaded[name],backup_prefix+name)
        rename(uploaded[stage_prefix+name],name)
    switched = list_assets()
    for name in local:
        verify(switched[name],name)
    gh('release','edit',tag,'--notes-file',release_notes,'--repo',repo)
    ready = True
except Exception:
    current = list_assets()
    by_id = {item['id']:item for item in current.values()}
    for name in local:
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
