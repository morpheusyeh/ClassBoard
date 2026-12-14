"""拆分 Swift 源文件后，逐项检查当前 Xcode 工程的文件引用、构建条目和 Sources 阶段。"""
from pathlib import Path
from collections import Counter
import re

app = Path(__file__).resolve().parents[1] / 'iOS/ClassBoard'
project = (app / 'ClassBoard.xcodeproj/project.pbxproj').read_text()
objects = dict(re.findall(r'"([A-F0-9]{24})"\s*=\s*\{([^{}]*)\};', project, re.S))
phases = [v for v in objects.values() if '"PBXSourcesBuildPhase"' in v]
assert len(phases) == 1
included = []
for item in re.findall(r'"([A-F0-9]{24})"', phases[0]):
    ref = re.search(r'"fileRef"\s*=\s*"([A-F0-9]{24})"', objects[item])[1]
    path = re.search(r'"path"\s*=\s*"([^"]+)"', objects[ref])[1]
    included.append(path)
expected = [p.name for p in (app/'Sources').glob('*.swift')]
assert expected and Counter(included) == Counter(expected), (included, expected)
print('PASS: Xcode source membership for', len(included), 'Swift files')
