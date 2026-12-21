import hashlib, json, os, sys
d = sys.argv[1]; ver = sys.argv[2]
files = [{"name": n, "sha256": hashlib.sha256(open(os.path.join(d, n), 'rb').read()).hexdigest()} for n in sorted(os.listdir(d)) if n.endswith('.jar')]
json.dump({"version": ver, "files": files}, open(os.path.join(d, 'manifest.json'), 'w'), indent=2)
print(json.dumps(files, indent=1))
