"""Reference geometry and adversarial checks; does not run Kotlin."""
import numpy as np
from PIL import Image, ImageDraw
from pathlib import Path
HERE=Path(__file__).parent

def frame_for(aspect=.65, roll=0, mirror=False):
    # Physical face-width units. Asymmetric features/roll make mirror & aspect mistakes observable.
    a=np.deg2rad(roll); ex=np.array([np.cos(a),np.sin(a)])*(-1 if mirror else 1)
    ey=np.array([-np.sin(a),np.cos(a)])
    axes=np.array([ex,ey],dtype=np.float32)
    frame=np.array([.5,.43,aspect,.39],dtype=np.float32)
    oval=np.array([0,.105,.54,.70],dtype=np.float32)
    regions=np.array([
        [.01,.49,.40,.29],[-.31,.21,.25,.23],[.30,.23,.25,.23],
        [0,.11,.19,.23],[.02,.36,.40,.17],[-.22,0,.255,.20],[.22,.015,.255,.20]
    ],dtype=np.float32)
    return frame,axes,oval,regions

def taper(t):
    q=np.clip(t,0,1)
    return 1-q*q*(3-2*q)

def axis_source(d,r,s):
    t=np.minimum(np.abs(d)/r,1)
    return d*(1+(1/s-1)*taper(t))

def sample(p,frame,axes,oval,regions,scales,strength=1):
    p=np.asarray(p,dtype=np.float32)
    t=(p-frame[:2])*np.array([frame[2],1],np.float32)/frame[3]
    q=t@axes.T
    dist=np.linalg.norm((q-oval[:2])/oval[2:],axis=-1)
    w=strength*taper((dist-.70)/.30)
    for r,scale in zip(regions,scales):
        d=q-r[:2]
        valid=(np.abs(d[...,0])<r[2])&(np.abs(d[...,1])<r[3])
        sx=1+(scale[0]-1)*w*taper(abs(d[...,1])/r[3])
        nx=axis_source(d[...,0],r[2],sx)
        sy=1+(scale[1]-1)*w*taper(abs(nx)/r[2])
        nq=r[:2]+np.stack((nx,axis_source(d[...,1],r[3],sy)),axis=-1)
        q=np.where(valid[...,None],nq,q)
    out=frame[:2]+(q@axes)*frame[3]/np.array([frame[2],1],np.float32)
    return np.where((dist>=1)[...,None],p,np.clip(out,0,1))

SCALES=np.array([[1,.78],[1.40,1.40],[1.40,1.40],[.66,.74],[1.85,1.45],[2.15,2.4],[2.15,2.4]],np.float32)

def main():
    # Each axis map monotonic across full allowed range.
    x=np.linspace(-1,1,10001)
    for scale in np.linspace(.45,2.5,42):
        assert np.min(np.diff(axis_source(x,1,scale)))>0
    print("Axis monotonicity: 42/42")
    n=301
    y,x=np.mgrid[0:1:complex(n),0:1:complex(n)]
    pts=np.stack((x,y),axis=-1).astype(np.float32)
    for ratio in [.5625,1,1.7778]:
        for roll in [0,20,45,90]:
            for mirror in [False,True]:
                frame,axes,oval,regions=frame_for(ratio,roll,mirror)
                args=(frame,axes,oval,regions,SCALES)
                assert np.max(np.abs(sample(pts,*args,0)-pts))<1e-6
                out=sample(pts,*args)
                assert np.isfinite(out).all()
                local=((pts-frame[:2])*[ratio,1]/frame[3])@axes.T
                exterior=np.linalg.norm((local-oval[:2])/oval[2:],axis=-1)>=1
                assert np.array_equal(out[exterior],pts[exterior])
                # Exclude edge-clamped image pixels. Check Jacobian of composed map.
                du=np.gradient(out[...,0],axis=1)*(n-1); dv=np.gradient(out[...,1],axis=0)*(n-1)
                cross1=np.gradient(out[...,0],axis=0)*(n-1); cross2=np.gradient(out[...,1],axis=1)*(n-1)
                det=du*dv-cross1*cross2
                interior=(out[...,0]>.008)&(out[...,0]<.992)&(out[...,1]>.008)&(out[...,1]<.992)
                assert det[interior].min()>0, (ratio,roll,mirror,det[interior].min())
                print(f"aspect={ratio} roll={roll} mirror={mirror}: min det {det[interior].min():.3f}")
    print("24/24 composed default geometry cases pass; no outside-oval displacement; zero-strength identity.")
if __name__=='__main__': main()
