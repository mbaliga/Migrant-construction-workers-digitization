"""Shape every word on the site with the cut fonts and with the whole ones, and say which words differ.

    python3 site/tools/check_fonts.py <folder holding the unpacked @fontsource-variable packages>
"""
import json,re,glob,io,os,sys
from concurrent.futures import ProcessPoolExecutor
import uharfbuzz as hb
from fontTools.ttLib import TTFont
S=os.path.join(os.path.dirname(os.path.abspath(__file__)),'../src/')
X=sys.argv[1]
F={'te':('anek-telugu-telugu','telu'),'hi':('anek-devanagari-devanagari','deva'),'bho':('anek-devanagari-devanagari','deva'),'kn':('anek-kannada-kannada','knda'),'ta':('anek-tamil-tamil','taml'),'or':('anek-odia-oriya','orya'),'ur':('noto-nastaliq-urdu-arabic','arab')}
L=json.load(open(S+'languages.json'))
def ld(p,w):
    t=TTFont(p);t.flavor=None;b=io.BytesIO();t.save(b);f=hb.Font(hb.Face(b.getvalue()));f.set_variations({'wght':w});return f
def sh(f,w):
    b=hb.Buffer();b.add_str(w);b.guess_segment_properties();hb.shape(f,b)
    out=[]
    for i,p in zip(b.glyph_infos,b.glyph_positions):
        e=f.get_glyph_extents(i.codepoint); out.append((i.codepoint==0,p.x_advance,p.x_offset,p.y_offset,e and (e.x_bearing,e.y_bearing,e.width,e.height)))
    return out
def near(a,b):
    if len(a)!=len(b): return False
    for x,y in zip(a,b):
        if x[0]!=y[0]: return False
        fx=[*x[1:4],*(x[4] or ())];fy=[*y[1:4],*(y[4] or ())]
        if len(fx)!=len(fy) or any(abs(p-q)>8 for p,q in zip(fx,fy)): return False
    return True
def go(l):
    pk,cut=F[l]; w=500 if l=='ur' else 700
    A=ld(glob.glob(f'{X}/**/{pk}-wght-normal.woff2',recursive=True)[0],w);B=ld(S+f'assets/fonts/{cut}.woff2',w)
    T=json.load(open(S+f'text/{l}.json'));W={x for v in [*T.values(),L[l]['brand']] for x in re.findall('[\u0600-\u06ff\u0900-\u0dff\u200c\u200d]+',v)}
    bad=[x for x in W if not near(sh(A,x),sh(B,x))]
    N=ld(S+f'assets/fonts/name-{cut}.woff2',600);A=ld(glob.glob(f'{X}/**/{pk}-wght-normal.woff2',recursive=True)[0],500 if l=='ur' else 600)
    return l,len(W),'bad',len(bad),bad[:6],'name ok',near(sh(A,L[l]['name']),sh(N,L[l]['name']))
if __name__=='__main__':
    with ProcessPoolExecutor() as e:
        done=list(e.map(go,F))
    for r in done: print(*r)
    sys.exit(any(r[3] or not r[-1] for r in done))
