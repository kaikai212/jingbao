#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""检查训练环境：GPU / torch / ultralytics"""
import subprocess
import sys

print("=== NVIDIA GPU ===")
try:
    r = subprocess.run(
        ["nvidia-smi", "--query-gpu=name,memory.total,driver_version", "--format=csv"],
        capture_output=True, text=True, timeout=20)
    print(r.stdout.strip() or r.stderr.strip() or "  (无输出)")
except Exception as e:
    print("  nvidia-smi 不可用:", type(e).__name__)

print()
print("=== 系统 Python (G:\\Python) ===")
PY = r"G:\Python\python.exe"
try:
    r = subprocess.run([PY, "-c", "import sys;print(sys.version)"], capture_output=True, text=True, timeout=30)
    print("  ", r.stdout.strip() or r.stderr.strip())
except Exception as e:
    print("  不可用:", type(e).__name__)
    sys.exit(0)

for pkg in ["torch", "ultralytics", "cv2", "numpy"]:
    r = subprocess.run([PY, "-c", f"import {pkg};print(getattr({pkg},'__version__','?'))"],
                       capture_output=True, text=True, timeout=60)
    if r.returncode == 0:
        print(f"  {pkg:<12} {r.stdout.strip()}")
    else:
        err = (r.stderr or "").strip().splitlines()
        print(f"  {pkg:<12} 未安装 / 导入失败: {err[-1][:70] if err else '?'}")

code = (
    "import torch\n"
    "print('cuda_available:', torch.cuda.is_available())\n"
    "print('device:', torch.cuda.get_device_name(0) if torch.cuda.is_available() else 'CPU only')\n"
    "print('torch_cuda_ver:', torch.version.cuda)\n"
)
r = subprocess.run([PY, "-c", code], capture_output=True, text=True, timeout=90)
print("  --- torch device ---")
for line in (r.stdout or r.stderr).strip().splitlines():
    print("   ", line[:100])
