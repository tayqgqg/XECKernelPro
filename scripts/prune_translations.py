#!/usr/bin/env python3
"""Drop Indonesian strings that upstream removed (lint: ExtraTranslation)."""
import re,glob,collections,sys
res='manager/app/src/main/res/'
def names(f):
    return set(re.findall(r'<(?:string|plurals|string-array)\s[^>]*?name="([^"]+)"',open(f).read()))
default=set()
for f in glob.glob(res+'values/*.xml'): default|=names(f)
total=0
for f in glob.glob(res+'values-in/*.xml'):
    extra=names(f)-default
    if not extra: continue
    s=open(f).read()
    for n in extra:
        s,c=re.subn(r'[ \t]*<(string|plurals|string-array)\s[^>]*?name="%s"[^>]*?(/>|>.*?</\1>)[ \t]*\n?'%re.escape(n),'',s,flags=re.S)
        total+=c
    open(f,'w').write(s); print(f,len(extra),sorted(extra)[:5])
print('removed',total)
import xml.dom.minidom
for f in glob.glob(res+'values-in/*.xml'):
    xml.dom.minidom.parse(f); assert not names(f)-default
print('XML OK')
