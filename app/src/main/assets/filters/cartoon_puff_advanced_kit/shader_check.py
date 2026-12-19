"""Compile and link the actual patched fragment shader on Mesa GLES 3.
Also executes its advanced branch against a UV ramp to validate CPU reference.
No Android device and no Kotlin execution."""
import ctypes as C
import os, re
import numpy as np
from pathlib import Path
from geometry_check import frame_for, SCALES, sample
os.environ.setdefault("EGL_PLATFORM","surfaceless")
egl=C.CDLL("libEGL.so.1"); gl=C.CDLL("libGLESv2.so.2")
I=C.c_int; U=C.c_uint; F=C.c_float; P=C.c_void_p; B=C.c_char_p
def bind(lib,name,restype,*args):
 f=getattr(lib,name);f.restype=restype;f.argtypes=list(args);return f
getD=bind(egl,"eglGetDisplay",P,P)
init=bind(egl,"eglInitialize",U,P,C.POINTER(I),C.POINTER(I))
bindapi=bind(egl,"eglBindAPI",U,U)
choose=bind(egl,"eglChooseConfig",U,P,C.POINTER(I),C.POINTER(P),I,C.POINTER(I))
pbuffer=bind(egl,"eglCreatePbufferSurface",P,P,P,C.POINTER(I))
context=bind(egl,"eglCreateContext",P,P,P,P,C.POINTER(I))
current=bind(egl,"eglMakeCurrent",U,P,P,P,P)
d=getD(None); maj=I();mi=I()
assert d and init(d,C.byref(maj),C.byref(mi))
assert bindapi(0x30A0)
cfg=P(); n=I()
assert choose(d,(I*15)(0x3033,1,0x3040,0x40,0x3024,8,0x3023,8,0x3022,8,0x3021,8,0x3038,0,0),C.byref(cfg),1,C.byref(n)) and n.value
W,H=256,384
surf=pbuffer(d,cfg,(I*5)(0x3057,W,0x3056,H,0x3038))
ctx=context(d,cfg,None,(I*3)(0x3098,3,0x3038))
assert surf and ctx and current(d,surf,surf,ctx)
create=bind(gl,"glCreateShader",U,U); source=bind(gl,"glShaderSource",None,U,I,C.POINTER(B),C.POINTER(I))
compile=bind(gl,"glCompileShader",None,U); value=bind(gl,"glGetShaderiv",None,U,U,C.POINTER(I)); log=bind(gl,"glGetShaderInfoLog",None,U,I,C.POINTER(I),P)
def shader(mode,s):
 a=create(mode); bs=B(s.encode()); source(a,1,C.byref(bs),None);compile(a);v=I();value(a,0x8B81,C.byref(v))
 if not v.value:
  buf=C.create_string_buffer(100000);log(a,len(buf),None,buf);raise RuntimeError(buf.value.decode())
 return a
fs=(Path(__file__).parent/"FS_POST.glsl").read_text()
vs="""#version 300 es
out vec2 vTexCoord;
void main(){vec2 p=vec2(float((gl_VertexID<<1)&2),float(gl_VertexID&2));
vTexCoord=p;gl_Position=vec4(p*2.0-1.0,0.,1.);}
"""
a=shader(0x8B31,vs); b=shader(0x8B30,fs)
cp=bind(gl,"glCreateProgram",U); attach=bind(gl,"glAttachShader",None,U,U);link=bind(gl,"glLinkProgram",None,U);pval=bind(gl,"glGetProgramiv",None,U,U,C.POINTER(I));plog=bind(gl,"glGetProgramInfoLog",None,U,I,C.POINTER(I),P)
p=cp();attach(p,a);attach(p,b);link(p);v=I();pval(p,0x8B82,C.byref(v))
if not v.value:
 buf=C.create_string_buffer(10000);plog(p,len(buf),None,buf);raise RuntimeError(buf.value.decode())
print("Actual FS_POST: GLES3 compile and link PASS")
use=bind(gl,"glUseProgram",None,U);loc=bind(gl,"glGetUniformLocation",I,U,B)
u1i=bind(gl,"glUniform1i",None,I,I);u1f=bind(gl,"glUniform1f",None,I,F)
u4=bind(gl,"glUniform4fv",None,I,I,C.POINTER(F));u2=bind(gl,"glUniform2fv",None,I,I,C.POINTER(F))
def upload(name,x,fn,k):
 arr=np.ascontiguousarray(x,dtype=np.float32);u=loc(p,name.encode());assert u>=0,name;fn(u,arr.size//k,arr.ctypes.data_as(C.POINTER(F)))
use(p);u1i(loc(p,b"uEffectType"),11);u1i(loc(p,b"uSceneTex"),0)
gen=bind(gl,"glGenTextures",None,I,C.POINTER(U));bt=bind(gl,"glBindTexture",None,U,U);ti=bind(gl,"glTexImage2D",None,U,I,I,I,I,I,U,U,P);param=bind(gl,"glTexParameteri",None,U,U,I)
tex=U();gen(1,C.byref(tex));bt(0x0DE1,tex)
# 8-bit UV gradient, red=u, green=top-down v. GL texture row0 is at bottom.
yy,xx=np.mgrid[0:H,0:W]
uv=np.stack(((xx+.5)/W,1-(yy+.5)/H),axis=-1)
img=np.zeros((H,W,4),np.uint8);img[:,:,:2]=np.round(uv*255).astype(np.uint8);img[:,:,3]=255
ti(0x0DE1,0,0x8058,W,H,0,0x1908,0x1401,img.ctypes.data_as(P))
for k,val in [(0x2801,0x2601),(0x2800,0x2601),(0x2802,0x812F),(0x2803,0x812F)]:param(0x0DE1,k,val)
vp=bind(gl,"glViewport",None,I,I,I,I);draw=bind(gl,"glDrawArrays",None,U,I,I);read=bind(gl,"glReadPixels",None,I,I,I,I,U,U,P);err=bind(gl,"glGetError",U)
vp(0,0,W,H);result=np.empty_like(img)
for roll in [0,40,90]:
 for mirror in [False,True]:
  frame,axes,oval,regions=frame_for(W/H,roll,mirror)
  upload("uCartoonFrame",frame,u4,4);upload("uCartoonAxes",axes,u4,4);upload("uCartoonOval",oval,u4,4)
  upload("uCartoonRegions[0]",regions,u4,4);upload("uCartoonScales[0]",SCALES,u2,2)
  for strength in [0.,.55,1.]:
   u1f(loc(p,b"uCartoonStrength"),strength);draw(4,0,3);read(0,0,W,H,0x1908,0x1401,result.ctypes.data_as(P));assert err()==0
   expected=sample(uv,frame,axes,oval,regions,SCALES,strength)
   diff=np.abs(result[:,:,:2].astype(float)/255-expected)
   # RGBA8 quantisation + mediump + bilinear gradient.
   assert diff.max()<.016,(roll,mirror,strength,diff.max())
   print(f"UV parity {roll=} {mirror=} {strength=}: max error {diff.max():.5f}")
print("18/18 GPU/reference UV ramp checks PASS (Mesa software GLES; not Android).")
