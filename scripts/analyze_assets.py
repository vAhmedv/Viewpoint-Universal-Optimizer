import os
import struct
import json
from collections import defaultdict

MODELS_DIR = r"C:\Users\Ahmed\Desktop\DOSYALAR\Antigravity Projeler\PZViewpoint\raw_sources\6282_models"

def get_png_dimensions(file_path):
    try:
        with open(file_path, 'rb') as f:
            header = f.read(24)
            if len(header) >= 24 and header[:8] == b'\x89PNG\r\n\x1a\n':
                # IHDR chunk starts at byte 12 (4 bytes length, 4 bytes chunk type 'IHDR')
                # width at 16..20, height at 20..24
                w, h = struct.unpack('>II', header[16:24])
                return w, h
    except Exception as e:
        pass
    return None, None

def analyze():
    print("Starting asset scan on:", MODELS_DIR)
    
    total_files = 0
    total_bytes = 0
    file_types = defaultdict(lambda: {'count': 0, 'size': 0})
    
    png_resolutions = defaultdict(int)
    png_total_raw_ram = 0 # in bytes: w * h * 4
    png_files = []
    
    package_files = []
    model_files = []
    
    for root, dirs, files in os.walk(MODELS_DIR):
        for file in files:
            total_files += 1
            fpath = os.path.join(root, file)
            size = os.path.getsize(fpath)
            total_bytes += size
            
            ext = os.path.splitext(file)[1].lower()
            file_types[ext]['count'] += 1
            file_types[ext]['size'] += size
            
            if file.startswith("package") and ext == ".properties":
                package_files.append((fpath, size))
            elif ext in ['.glb', '.gltf', '.fbx', '.obj', '.x', '.dae']:
                model_files.append((fpath, size, ext))
            elif ext == '.png':
                w, h = get_png_dimensions(fpath)
                if w and h:
                    png_resolutions[(w, h)] += 1
                    raw_ram = w * h * 4
                    png_total_raw_ram += raw_ram
                    png_files.append((fpath, w, h, size, raw_ram))
                else:
                    png_resolutions[('unknown', 'unknown')] += 1
                    png_files.append((fpath, 0, 0, size, 0))

    print(f"\n--- TOTAL SCAN RESULTS ---")
    print(f"Total Files: {total_files}")
    print(f"Total Disk Size: {total_bytes / (1024**3):.3f} GB ({total_bytes / (1024**2):.1f} MB)")
    
    print(f"\n--- FILE TYPES DISTRIBUTION ---")
    for ext, data in sorted(file_types.items(), key=lambda x: x[1]['size'], reverse=True):
        print(f"  {ext if ext else '[no ext]'}: {data['count']} files, {data['size'] / (1024**2):.2f} MB")
        
    print(f"\n--- PACKAGE.PROPERTIES FILES ({len(package_files)}) ---")
    for pf, sz in sorted(package_files):
        print(f"  {os.path.relpath(pf, MODELS_DIR)} ({sz} bytes)")

    print(f"\n--- PNG TEXTURE RESOLUTIONS & MEMORY USAGE ---")
    print(f"Total PNG Count: {len(png_files)}")
    print(f"Total Uncompressed RAM footprint (RGBA 4 bytes/pixel): {png_total_raw_ram / (1024**3):.3f} GB ({png_total_raw_ram / (1024**2):.1f} MB)")
    for (w, h), count in sorted(png_resolutions.items(), key=lambda x: x[1], reverse=True):
        ram_per_tex = (w * h * 4) if isinstance(w, int) and isinstance(h, int) else 0
        total_ram_for_res = ram_per_tex * count
        print(f"  {w}x{h}: {count} textures -> {total_ram_for_res / (1024**2):.2f} MB RAM ({ram_per_tex / (1024**2):.2f} MB each)")

    print(f"\n--- 3D MODEL FILES ({len(model_files)}) ---")
    model_ext_counts = defaultdict(int)
    for _, _, ext in model_files:
        model_ext_counts[ext] += 1
    for ext, count in model_ext_counts.items():
        print(f"  Model format {ext}: {count} files")

    # Sample read package.properties
    if package_files:
        print("\n--- SAMPLE PACKAGE.PROPERTIES CONTENT (First 3) ---")
        for pf, _ in sorted(package_files)[:3]:
            print(f"\nFile: {os.path.relpath(pf, MODELS_DIR)}")
            try:
                with open(pf, 'r', encoding='utf-8', errors='ignore') as f:
                    lines = [line.strip() for line in f if line.strip() and not line.startswith('#')][:15]
                    for l in lines:
                        print("   ", l)
            except Exception as e:
                print("   Error reading:", e)

    # Save summary json
    summary = {
        'total_files': total_files,
        'total_disk_bytes': total_bytes,
        'file_types': {k: v for k, v in file_types.items()},
        'total_png_count': len(png_files),
        'png_uncompressed_ram_bytes': png_total_raw_ram,
        'png_resolutions': {f"{w}x{h}": c for (w, h), c in png_resolutions.items()},
        'package_count': len(package_files),
        'model_count': len(model_files),
        'model_formats': dict(model_ext_counts)
    }
    with open(r"C:\Users\Ahmed\Desktop\DOSYALAR\Antigravity Projeler\PZViewpoint\docs\asset_audit.json", "w", encoding="utf-8") as f:
        json.dump(summary, f, indent=2)
    print("\nSaved summary to docs/asset_audit.json")

if __name__ == '__main__':
    analyze()
