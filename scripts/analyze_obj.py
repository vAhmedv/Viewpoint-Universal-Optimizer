import os
import glob
import random
from collections import defaultdict

MODELS_DIR = r"C:\Users\Ahmed\Desktop\DOSYALAR\Antigravity Projeler\PZViewpoint\raw_sources\6282_models"

def count_obj(path):
    v_count = 0
    f_count = 0
    vt_count = 0
    vn_count = 0
    try:
        with open(path, 'r', encoding='utf-8', errors='ignore') as f:
            for line in f:
                if line.startswith('v '):
                    v_count += 1
                elif line.startswith('f '):
                    f_count += 1
                elif line.startswith('vt '):
                    vt_count += 1
                elif line.startswith('vn '):
                    vn_count += 1
    except Exception:
        pass
    return v_count, f_count, vt_count, vn_count

def run():
    print("Collecting OBJ files...")
    obj_files = []
    for root, _, files in os.walk(MODELS_DIR):
        for f in files:
            if f.lower().endswith('.obj'):
                obj_files.append(os.path.join(root, f))
                
    total_obj = len(obj_files)
    print(f"Total OBJ files found: {total_obj}")
    if not total_obj:
        return
        
    # Sample 1000 files randomly or if fast all
    # Let's sample 1500 files to get accurate statistics quickly
    sample_size = min(1500, total_obj)
    sample = random.sample(obj_files, sample_size)
    
    total_v = 0
    total_f = 0
    total_vt = 0
    total_vn = 0
    max_f = 0
    max_f_file = ""
    min_f = 999999
    min_f_file = ""
    
    face_bins = defaultdict(int)
    
    for p in sample:
        v, f, vt, vn = count_obj(p)
        total_v += v
        total_f += f
        total_vt += vt
        total_vn += vn
        if f > max_f:
            max_f = f
            max_f_file = p
        if f < min_f and f > 0:
            min_f = f
            min_f_file = p
            
        if f < 100:
            face_bins["<100"] += 1
        elif f < 500:
            face_bins["100-500"] += 1
        elif f < 1000:
            face_bins["500-1k"] += 1
        elif f < 5000:
            face_bins["1k-5k"] += 1
        elif f < 10000:
            face_bins["5k-10k"] += 1
        else:
            face_bins[">10k"] += 1

    avg_v = total_v / sample_size
    avg_f = total_f / sample_size
    avg_vt = total_vt / sample_size
    avg_vn = total_vn / sample_size
    
    print("\n--- OBJ MODEL POLYGON / VERTEX AUDIT (Sample: %d files) ---" % sample_size)
    print(f"Average Vertices (v): {avg_v:.1f}")
    print(f"Average Faces/Polygons (f): {avg_f:.1f}")
    print(f"Average UVs (vt): {avg_vt:.1f}")
    print(f"Average Normals (vn): {avg_vn:.1f}")
    print(f"Estimated Total Vertices across all {total_obj} models: {avg_v * total_obj:,.0f}")
    print(f"Estimated Total Faces across all {total_obj} models: {avg_f * total_obj:,.0f}")
    print(f"Min Faces in sample: {min_f} ({os.path.basename(min_f_file)})")
    print(f"Max Faces in sample: {max_f} ({os.path.basename(max_f_file)})")
    
    print("\nPolygon Count Distribution:")
    for b in ["<100", "100-500", "500-1k", "1k-5k", "5k-10k", ">10k"]:
        pct = (face_bins[b] / sample_size) * 100
        print(f"  {b:8s}: {face_bins[b]:4d} models ({pct:.1f}%)")

if __name__ == '__main__':
    run()
