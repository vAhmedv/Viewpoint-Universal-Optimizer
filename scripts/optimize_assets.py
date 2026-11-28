import os
import sys
import shutil
import struct
import subprocess
import concurrent.futures
from pathlib import Path

SOURCE_DIR = Path(r"C:\Users\Ahmed\Desktop\DOSYALAR\Antigravity Projeler\PZViewpoint\raw_sources\6282_models\PZVoxelStudioViewpoint\common\media\voxel-studio")
TARGET_DIR = Path(r"C:\Users\Ahmed\Zomboid\mods\PZViewpointOptimizer\42\media\voxel-studio")
TEXCONV = Path(r"C:\Users\Ahmed\Desktop\DOSYALAR\Antigravity Projeler\PZViewpoint\tools\texconv.exe")

def get_png_dimensions(file_path):
    try:
        with open(file_path, 'rb') as f:
            header = f.read(24)
            if len(header) >= 24 and header[:8] == b'\x89PNG\r\n\x1a\n':
                w, h = struct.unpack('>II', header[16:24])
                return w, h
    except Exception:
        pass
    return None, None

def calculate_target_dims(w, h, max_dim=256):
    if w is None or h is None:
        return 256, 256
    
    # Scale down if either exceeds max_dim
    if w > max_dim or h > max_dim:
        scale = min(max_dim / float(w), max_dim / float(h))
        tw = int(round((w * scale) / 32.0)) * 32
        th = int(round((h * scale) / 32.0)) * 32
    else:
        # Snap to multiple of 32 (OpenGL BC7 mipmap & atlas shelf alignment rule)
        tw = int(round(w / 32.0)) * 32
        th = int(round(h / 32.0)) * 32
        
    tw = min(max_dim, max(32, tw))
    th = min(max_dim, max(32, th))
    return tw, th

def process_texture(png_path, out_dir):
    try:
        out_dir.mkdir(parents=True, exist_ok=True)
        w, h = get_png_dimensions(png_path)
        tw, th = calculate_target_dims(w, h, 256)
        
        dds_name = png_path.stem + ".dds"
        dds_path = out_dir / dds_name
        
        # Run texconv with 4 mip levels and BC7_UNORM
        cmd = [
            str(TEXCONV),
            "-f", "BC7_UNORM",
            "-m", "4",
            "-w", str(tw),
            "-h", str(th),
            "-y",
            "-nologo",
            "-o", str(out_dir),
            str(png_path)
        ]
        res = subprocess.run(cmd, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        if res.returncode == 0:
            return True
        else:
            # Fallback for corrupted PNGs: copy original PNG
            shutil.copy2(png_path, out_dir / png_path.name)
            return False
    except Exception as e:
        try:
            shutil.copy2(png_path, out_dir / png_path.name)
        except Exception:
            pass
        return False

def consolidate_packages():
    print("Consolidating package.properties manifests...")
    all_models = {}
    all_binds = {}
    
    package_files = sorted(list(SOURCE_DIR.glob("package*.properties")))
    print(f"Found {len(package_files)} manifest files to consolidate.")
    
    for pf in package_files:
        with open(pf, "r", encoding="utf-8", errors="ignore") as f:
            for line in f:
                line = line.strip()
                if not line or line.startswith("#"):
                    continue
                if line.startswith("model."):
                    k, v = line.split("=", 1)
                    all_models[k] = v
                elif line.startswith("bind."):
                    k, v = line.split("=", 1)
                    all_binds[k] = v

    print(f"Total Unique Models: {len(all_models)}")
    print(f"Total Unique Binds: {len(all_binds)}")
    
    # Write unified package.properties
    unified_content = [
        "# PZViewpointOptimizer Unified Package",
        "id=pz-voxel-studio-unified",
        "name=PZ Voxel Studio Models Unified (Optimized BC7)",
        "version=1",
        ""
    ]
    for k in sorted(all_models.keys()):
        unified_content.append(f"{k}={all_models[k]}")
    unified_content.append("")
    for k in sorted(all_binds.keys()):
        unified_content.append(f"{k}={all_binds[k]}")
        
    out_unified = TARGET_DIR / "package.properties"
    out_unified.parent.mkdir(parents=True, exist_ok=True)
    with open(out_unified, "w", encoding="utf-8") as f:
        f.write("\n".join(unified_content))
    print(f"Wrote unified manifest to {out_unified} ({len(unified_content)} lines)")
    
    # Write empty dummy manifests for package-2..16 and extra so original mod doesn't duplicate
    for pf in package_files:
        if pf.name == "package.properties":
            continue
        dummy_path = TARGET_DIR / pf.name
        with open(dummy_path, "w", encoding="utf-8") as f:
            f.write(f"# Dummy empty manifest to prevent duplicate loading of {pf.name}\n")
            f.write(f"id={pf.stem}-empty\nname={pf.stem} (Disabled by PZViewpointOptimizer)\nversion=1\n")

def run():
    print("=== PZViewpointOptimizer Asset Optimization Pipeline (OPT-1, OPT-2, OPT-3) ===")
    print(f"Source: {SOURCE_DIR}")
    print(f"Target: {TARGET_DIR}")
    
    TARGET_DIR.mkdir(parents=True, exist_ok=True)
    
    # 1. Consolidate manifests
    consolidate_packages()
    
    # 2. Gather all files
    print("\nScanning files in source...")
    png_tasks = []
    copy_tasks = []
    
    for root, dirs, files in os.walk(SOURCE_DIR):
        r_path = Path(root)
        rel_dir = r_path.relative_to(SOURCE_DIR)
        t_dir = TARGET_DIR / rel_dir
        
        for file in files:
            ext = os.path.splitext(file)[1].lower()
            src_f = r_path / file
            if ext == '.png':
                png_tasks.append((src_f, t_dir))
            elif ext in ['.obj', '.mtl']:
                copy_tasks.append((src_f, t_dir / file))
                
    print(f"Found {len(png_tasks)} PNG textures to convert to BC7 DDS.")
    print(f"Found {len(copy_tasks)} OBJ/MTL model files to copy.")
    
    # 3. Copy OBJ/MTL files
    print("\nCopying OBJ and MTL files...")
    for src_f, dst_f in copy_tasks:
        dst_f.parent.mkdir(parents=True, exist_ok=True)
        # For MTL, update map_Kd .png -> .dds
        if src_f.suffix.lower() == '.mtl':
            try:
                with open(src_f, 'r', encoding='utf-8', errors='ignore') as f:
                    mtl_content = f.read()
                # Replace .png with .dds in map_Kd lines
                lines = []
                for line in mtl_content.splitlines():
                    if line.strip().startswith("map_Kd ") and line.strip().lower().endswith(".png"):
                        line = line[:-4] + ".dds"
                    lines.append(line)
                with open(dst_f, 'w', encoding='utf-8') as f:
                    f.write("\n".join(lines))
            except Exception:
                shutil.copy2(src_f, dst_f)
        else:
            shutil.copy2(src_f, dst_f)
            
    print("OBJ and MTL files copied.")
    
    # 4. Batch convert textures using ThreadPool
    print(f"\nConverting {len(png_tasks)} PNGs to BC7 DDS using DirectCompute GPU acceleration...")
    success_count = 0
    fail_count = 0
    
    # Using 8 concurrent threads for texconv
    with concurrent.futures.ThreadPoolExecutor(max_workers=8) as executor:
        futures = {executor.submit(process_texture, src_f, t_dir): src_f for src_f, t_dir in png_tasks}
        done_count = 0
        total = len(futures)
        for future in concurrent.futures.as_completed(futures):
            done_count += 1
            if future.result():
                success_count += 1
            else:
                fail_count += 1
                
            if done_count % 1000 == 0 or done_count == total:
                print(f"Progress: {done_count}/{total} ({(done_count/total)*100:.1f}%) - Success: {success_count}, Failed: {fail_count}")

    print(f"\nFinished texture conversion! Success: {success_count}, Failed: {fail_count}")

if __name__ == '__main__':
    run()
