import sys, zipfile, os
base, dex, meta, out = sys.argv[1:5]
with zipfile.ZipFile(base, 'r') as zin, zipfile.ZipFile(out, 'w', zipfile.ZIP_DEFLATED) as zout:
    for item in zin.infolist():
        if item.filename == 'classes.dex' or item.filename.startswith('META-INF/xposed/'):
            continue
        zout.writestr(item, zin.read(item.filename))
    zout.write(dex, 'classes.dex')
    for name in sorted(os.listdir(meta)):
        p = os.path.join(meta, name)
        if os.path.isfile(p):
            zout.write(p, 'META-INF/xposed/' + name)
