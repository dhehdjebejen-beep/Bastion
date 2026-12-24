package dev.bastionac.argus.features;

import dev.bastionac.telemetry.SessionData;
import dev.bastionac.telemetry.Prim;
import java.util.Arrays;
import java.util.Comparator;
import static dev.bastionac.telemetry.TelemetryFormat.*;

/** Three-dimensional ray reconstruction and angular phase diagnostics. */
public final class CombatPredictionEngine {
    private CombatPredictionEngine() {}
    public record Vec(double x,double y,double z) {}
    public record Box(double minX,double minY,double minZ,double maxX,double maxY,double maxZ) {}
    public record Trace(boolean hit,double distance,double miss,double angle) {}
    public record Result(boolean history,double distance,double miss,double centerError,boolean backtrack,
                          double range,int candidates,boolean trailingOnly) {}
    public static Vec look(float yaw,float pitch) {
        double y=Math.toRadians(yaw),p=Math.toRadians(pitch);
        return new Vec(-Math.sin(y)*Math.cos(p),-Math.sin(p),Math.cos(y)*Math.cos(p));
    }
    /** Slab clipping, including parallel axes, inside origins and boxes behind the origin. */
    public static Trace trace(Vec e,Vec d,Box b) {
        Ray ray=new Ray();
        ray.look(d);
        ray.bounds(b.minX,b.minY,b.minZ,b.maxX,b.maxY,b.maxZ);
        double distance=ray.clip(e);
        if(!Double.isNaN(distance))return new Trace(true,distance,0,0);
        double miss=ray.closest();
        return new Trace(false,Double.POSITIVE_INFINITY,miss,Math.toDegrees(Math.atan2(miss,Math.max(1e-9,ray.at))));
    }

    /** Local to one invocation. Each interpolated box serves both eye positions. */
    private static final class Ray {
        private final double[] origin=new double[3],direction=new double[3],low=new double[3],high=new double[3];
        private final double[] cuts=new double[8]; // zero, at most six faces, infinity
        private double at;

        void look(Vec d) { direction[0]=d.x;direction[1]=d.y;direction[2]=d.z; }

        void bounds(double x0,double y0,double z0,double x1,double y1,double z1) {
            low[0]=x0;low[1]=y0;low[2]=z0;
            high[0]=x1;high[1]=y1;high[2]=z1;
        }

        double clip(Vec e) {
            origin[0]=e.x;origin[1]=e.y;origin[2]=e.z;
            double enter=0,exit=Double.POSITIVE_INFINITY;
            for(int k=0;k<3;k++) {
                if(Math.abs(direction[k])<1e-12) {
                    if(origin[k]<low[k]||origin[k]>high[k])return Double.NaN;
                } else {
                    double a=(low[k]-origin[k])/direction[k],z=(high[k]-origin[k])/direction[k];
                    enter=Math.max(enter,Math.min(a,z));exit=Math.min(exit,Math.max(a,z));
                    if(exit<enter)return Double.NaN;
                }
            }
            return exit>=enter?enter:Double.NaN;
        }

        // On a miss, minimise squared distance on each piece between consecutive faces.
        double closest() {
            int n=1;
            for(int k=0;k<3;k++)if(Math.abs(direction[k])>=1e-12) {
                double a=(low[k]-origin[k])/direction[k],z=(high[k]-origin[k])/direction[k];
                if(a>0)cuts[n++]=a;
                if(z>0)cuts[n++]=z;
            }
            java.util.Arrays.sort(cuts,1,n);
            cuts[n]=Double.POSITIVE_INFINITY;
            double best=Double.POSITIVE_INFINITY;
            at=0;
            for(int i=0;i<n;i++) {
                double l=cuts[i],r=cuts[i+1],m=Double.isFinite(r)?(l+r)/2:l+1;
                double numerator=0,denominator=0;
                for(int k=0;k<3;k++) {
                    double p=origin[k]+m*direction[k];
                    if(p<low[k]||p>high[k]) {
                        double edge=p<low[k]?low[k]:high[k];
                        numerator+=direction[k]*(edge-origin[k]);denominator+=direction[k]*direction[k];
                    }
                }
                double t=denominator>0?Math.max(l,Math.min(r,numerator/denominator)):l;
                double dist=0;
                for(int k=0;k<3;k++) {
                    double p=origin[k]+t*direction[k],q=Math.max(low[k],Math.min(high[k],p));
                    dist+=(p-q)*(p-q);
                }
                if(dist<best) {best=dist;at=t;}
            }
            return Math.sqrt(best);
        }
    }
    private static final class Point {
        long t;
        double x,y,z;
        float w,h;
    }

    /** Per analysis, not shared across threads or sessions. Only the occupied
     * prefix belongs to the current attack, including after a stable sort. */
    private static final class Track {
        Point[] points=new Point[24];
        int size;
        void add(long t,double x,double y,double z,float w,float h) {
            if(size==points.length)points=Arrays.copyOf(points,size*2);
            Point p=points[size];
            if(p==null)points[size]=p=new Point();
            p.t=t;p.x=x;p.y=y;p.z=z;p.w=w;p.h=h;
            size++;
        }
    }
    public static double range(SessionData s,long t) {
        int i=MovementFeatures.lowerBound(s.useT.a,s.useT.n,t+1)-1;
        int raw=i>=0&&i<s.useItem.n?s.useItem.a[i]:s.priorUseItem;
        long use=i>=0?s.useT.a[i]:s.priorUseT;
        int slot=MovementFeatures.lowerBound(s.slotT.a,s.slotT.n,use+1);
        if(raw<0||t-use>30000||(slot<s.slotT.n&&s.slotT.a[slot]<=t))return 3;
        if(s.itemRange!=null)return s.itemRange.applyAsDouble(raw);
        try {
            var item=net.minecraft.registry.Registries.ITEM.get(raw);
            return item!=null&&item.getComponents().contains(net.minecraft.component.DataComponentTypes.KINETIC_WEAPON)?4.5:3;
        } catch(Throwable e) {return 3;}
    }
    public static Result predict(SessionData s,SessionData.Attack a) {
        return predict(s,a,new Ray(),new Track(),true);
    }

    private static Result predict(SessionData s,SessionData.Attack a,Ray ray,Track track,boolean measureCenter) {
        int now=CombatFeatures.lastPos(s,a.t),before=now<0?-1:CombatFeatures.lastPos(s,s.moveT.a[now]-1);
        Vec eye=new Vec(a.eyeX,a.eyeY,a.eyeZ);
        Vec previous=before<0?null:new Vec(a.eyeX+s.moveX.a[before]-s.moveX.a[now],
                a.eyeY+s.moveY.a[before]-s.moveY.a[now],a.eyeZ+s.moveZ.a[before]-s.moveZ.a[now]);
        double ey=now<0?1.62:a.eyeY-s.moveY.a[now];
        int ping=Math.max(0,a.ping),minPing=ping,maxPing=ping;
        for(int i=MovementFeatures.lowerBound(s.pongT.a,s.pongT.n,a.t-10000);i<s.pongT.n&&s.pongT.a[i]<=a.t;i++) {
            minPing=Math.min(minPing,s.pongRtt.a[i]);maxPing=Math.max(maxPing,s.pongRtt.a[i]);
        }
        long from=a.t-maxPing-210,to=a.t-Math.max(0,minPing-60),oldFrom=a.t-ping-650,oldTo=a.t-ping-220;
        track.size=0;
        int samples=0;
        boolean sorted=true;
        for(int i=MovementFeatures.lowerBound(s.targetT.a,s.targetT.n,oldFrom-200);i<s.targetT.n&&s.targetT.a[i]<=a.t;i++) {
            if(s.targetId.a[i]!=a.targetId)continue;
            int p=CombatFeatures.lastPos(s,s.targetT.a[i]);if(p<0)continue;
            float historicalEye=s.moveEnv.n>p&&(s.moveEnv.a[p]&ENV_SNEAKING)!=0?1.27f:1.62f;
            // Preserve an observed nonstandard pose through its unchanged interval.
            double eyeAt=Math.abs(ey-1.62)<.05||Math.abs(ey-1.27)<.05?historicalEye:ey;
            long time=s.targetT.a[i];
            if(time>=from&&time<=to)samples++;
            if(track.size>0&&track.points[track.size-1].t>time)sorted=false;
            track.add(time,s.moveX.a[p]+s.targetDX.a[i],s.moveY.a[p]+eyeAt+s.targetDY.a[i],
                    s.moveZ.a[p]+s.targetDZ.a[i],s.targetHW.a[i],s.targetH.a[i]);
        }
        boolean history=samples>=2;
        // The feature pipeline uses only range and the opening fallback without
        // history. Public diagnostics still reconstruct the available samples.
        if(!history&&!measureCenter)return new Result(false,Double.POSITIVE_INFINITY,Double.POSITIVE_INFINITY,
                Double.POSITIVE_INFINITY,false,range(s,a.t),0,false);
        if(!sorted)Arrays.sort(track.points,0,track.size,Comparator.comparingLong(p->p.t));
        track.add(a.t,a.cx,a.cy,a.cz,a.halfWidth>0?a.halfWidth:.3f,a.height>0?a.height:1.8f);
        Vec d=look(a.yaw,a.pitch);
        ray.look(d);
        double distance=Double.POSITIVE_INFINITY,miss=Double.POSITIVE_INFINITY,center=Double.POSITIVE_INFINITY,oldDistance=Double.POSITIVE_INFINITY;
        double coreMiss = Double.POSITIVE_INFINITY;
        long coreFrom = a.t - ping - 170;
        int coreSamples = 0;
        int candidates=0;
        for(int i=0;i<track.size;i++) {
            Point p=track.points[i],q=i+1<track.size?track.points[i+1]:p;
            if (p.t >= coreFrom && p.t <= to && i+1 < track.size) coreSamples++;
            // Never bridge absent packets, a teleport-sized target jump or a dimension transition.
            long span=q.t-p.t;
            int steps=span>0&&span<=200&&Math.hypot(q.x-p.x,q.z-p.z)<3?(int)(span/10):0;
            for(int k=0;k<=steps;k++) {
                double f=steps==0?0:(double)k/steps;
                long time=p.t+(long)(span*f);
                boolean legal=time>=from&&time<=to,old=time>=oldFrom&&time<oldTo;
                if(!legal&&!old)continue;
                double cx=p.x+(q.x-p.x)*f,cy=p.y+(q.y-p.y)*f,cz=p.z+(q.z-p.z)*f;
                // Expand in world coordinates before subtracting the eye. Preserve
                // the left dimensions and rounding order even at shared endpoints.
                ray.bounds(cx-p.w-.03,cy-p.h/2-.03,cz-p.w-.03,cx+p.w+.03,cy+p.h/2+.03,cz+p.w+.03);
                for(int j=0;j<(previous==null?1:2);j++) {
                    Vec e=j==0?eye:previous;
                    double entry=ray.clip(e);
                    boolean hit=!Double.isNaN(entry);
                    if(legal) {
                        candidates++;
                        if(hit)distance=Math.min(distance,entry);
                        // The older window needs only an intersection. In the legal
                        // window a previous hit already gives the minimum possible miss.
                        boolean core=time>=coreFrom;
                        if(miss!=0||(core&&coreMiss!=0)) {
                            double gap=hit?0:ray.closest();
                            if(core)coreMiss=Math.min(coreMiss,gap);
                            miss=Math.min(miss,gap);
                        }
                        if(measureCenter) {
                            double x=cx-e.x,y=cy-e.y,z=cz-e.z,len=Math.sqrt(x*x+y*y+z*z);
                            if(len>1e-9)center=Math.min(center,Math.toDegrees(Math.acos(Math.max(-1,Math.min(1,(x*d.x+y*d.y+z*d.z)/len)))));
                        }
                    }
                    if(old&&hit)oldDistance=Math.min(oldDistance,entry);
                }
            }
        }
        double range=range(s,a.t);
        boolean back=history&&(distance>range+.15||miss>.15)&&oldDistance<=range;
        // Only a population of such hits is meaningful. Keep the broad legal band
        // for the existing backtrack decision, even when a narrow view is unlikely.
        boolean trailing = coreSamples >= 3 && coreMiss > .25 && oldDistance <= range;
        return new Result(history,distance,miss,center,back,range,candidates,trailing);
    }
    /** Horizontal distance to the first point on a translating square along a unit ray.
     * The swept shape is a segment plus a square. Apart from X and Z, its only
     * possible face normal is perpendicular to the segment. */
    static double projectedEntry(double x0, double z0, double x1, double z1, double half,
                                 double lookX, double lookZ) {
        double dx = x1 - x0, dz = z1 - z0;
        double near = 0, far = Double.POSITIVE_INFINITY;
        for (int axis = 0; axis < 3; axis++) {
            double lo, hi, slope;
            if (axis == 0) {
                lo = Math.min(x0, x1) - half;
                hi = Math.max(x0, x1) + half;
                slope = lookX;
            } else if (axis == 1) {
                lo = Math.min(z0, z1) - half;
                hi = Math.max(z0, z1) + half;
                slope = lookZ;
            } else {
                double center = x0 * dz - z0 * dx;
                double support = half * (Math.abs(dx) + Math.abs(dz));
                lo = center - support;
                hi = center + support;
                slope = lookX * dz - lookZ * dx;
            }
            if (slope == 0) {
                if (lo > 0 || hi < 0) return Double.POSITIVE_INFINITY;
            } else {
                near = Math.max(near, (slope > 0 ? lo : hi) / slope);
                far = Math.min(far, (slope > 0 ? hi : lo) / slope);
                if (near > far) return Double.POSITIVE_INFINITY;
            }
        }
        return near;
    }

    /** Estimate the near surface at click time, separately from the broad veto window.
     * Use the actual attack origin and the measured radial change of the tracked target.
     * A broad-window ray hit must exist; an angular miss is never a reach sample. */
    static double excess(SessionData s, SessionData.Attack a, Result ray) {
        if (!ray.history || !Double.isFinite(ray.distance) || ray.range > 3 || a.distance < 2.7) return 0;
        // The position applied before the attack is the source of its eye coordinates.
        // A sub-tick click and that position can have different wall-clock timestamps.
        long anchor = a.t;
        if (a.moves > 0 && a.moves <= s.moveT.n) {
            long t = s.moveT.a[a.moves-1];
            if (Math.abs(t-a.t) <= 50) anchor = t;
        }
        long seen = anchor - a.ping - 100;
        // Interpolate the client's view at both ends of a one-tick uncertainty
        // interval. Widen it for RTT drift instead of selecting the best delay.
        long lo = seen - 50, hi = seen + 50;
        for (int i=MovementFeatures.lowerBound(s.pongT.a,s.pongT.n,a.t-5000);i<s.pongT.n&&s.pongT.a[i]<=a.t;i++) {
            long shifted = seen + a.ping - s.pongRtt.a[i];
            lo = Math.min(lo, shifted-50);
            hi = Math.max(hi, shifted+50);
        }
        if (hi-lo > 170 || hi > a.t) return 0;
        double yaw = Math.toRadians(a.yaw);
        double lookX = -Math.sin(yaw), lookZ = Math.cos(yaw);
        double elapsed = surface(s,a,ray.range,lo,hi,lookX,lookZ,-1);
        if (!(elapsed > 0) || s.serverTickT.n == 0) return elapsed;
        // TARGET is relative to the eye at server tick end. A movement can
        // arrive before that tick and be processed after the snapshot. Only
        // count excess supported by both reconstructions of the same interval.
        int prefix = markerPrefix(s,a);
        return prefix < 0 ? 0 : Math.min(elapsed,surface(s,a,ray.range,lo,hi,lookX,lookZ,prefix));
    }

    private static int marker(SessionData s, long t) {
        int j = Physical.at(s.serverTickT,t);
        if (j >= s.serverTickT.n || s.serverTickT.a[j] != t
                || j+1 < s.serverTickT.n && s.serverTickT.a[j+1] == t) return -1;
        return j;
    }

    private static boolean same(double x, double y) {
        return Math.abs(x-y) <= .5 / Q;
    }

    // Movement tick indices count the entire file, while a replay may have
    // removed a prefix of markers. A unique STATE pose brackets its own marker:
    // the last position precedes it, and the next position follows it. A move
    // received after the preceding marker also gives an upper bound on the offset.
    static int markerPrefix(SessionData s, SessionData.Attack a) {
        int end = a.moves;
        if (end <= 0 || end > s.moveT.n || s.moveServerTick.n != s.moveT.n
                || !same(s.moveX.a[end-1],a.eyeX) || !same(s.moveZ.a[end-1],a.eyeZ)) return -1;
        if (s.moveServerTick.a[0] == 0) return 0;
        if (a.states < 1 || a.states > s.states.size()) return -1;
        var state = s.states.get(a.states-1);
        int j = marker(s,state.t);
        if (j < 0) return -1;
        int first = MovementFeatures.lowerBound(s.moveT.a,end,state.t-150);
        int after = MovementFeatures.lowerBound(s.moveT.a,end,state.t+1);
        if (after-first > 10) return -1;
        int offset = -1, next = after;
        while (next < end && next-after < 10 && (s.moveFlags.a[next]&MV_POS) == 0) next++;
        int upper = next < end && (s.moveFlags.a[next]&MV_POS) != 0
                ? s.moveServerTick.a[next]-1-j : Integer.MAX_VALUE;
        for (int i=after-1;i>=first;i--) {
            if ((s.moveFlags.a[i]&MV_POS) == 0) continue;
            int count = s.moveServerTick.a[i];
            upper = Math.min(upper,count-Physical.at(s.serverTickT,s.moveT.a[i]));
            int lower = Math.max(0,count-j);
            if (lower <= upper && same(s.moveX.a[i],state.x) && same(s.moveZ.a[i],state.z)
                    && same(s.moveY.a[i],state.y)) {
                if (lower != upper || offset >= 0 && offset != lower) return -1;
                offset = lower;
            }
            upper = Math.min(upper,count-1-j);
        }
        return offset;
    }

    private static int applied(SessionData s, int end, long t, int prefix) {
        int j = marker(s,t);
        if (j < 0) return -1;
        int low = 0, high = end;
        while (low < high) {
            int mid = (low+high) >>> 1;
            if (s.moveServerTick.a[mid] <= (long)prefix+j) low = mid+1;
            else high = mid;
        }
        for (int i=low-1;i>=0 && low-i<=10;i--) {
            if ((s.moveFlags.a[i]&MV_POS) != 0) return s.moveT.a[i] <= t ? i : -1;
        }
        return -1;
    }

    private static double surface(SessionData s, SessionData.Attack a, double range, long lo, long hi,
                                  double lookX, double lookZ, int prefix) {
        double x = 0, z = 0, half = 0, min = Double.POSITIVE_INFINITY;
        double now = Math.hypot(a.cx-a.eyeX,a.cz-a.eyeZ);
        long last = 0;
        int count = 0;
        boolean covered = false;
        double first = Double.POSITIVE_INFINITY;
        for (int i=MovementFeatures.lowerBound(s.targetT.a,s.targetT.n,lo-95);
             i<s.targetT.n && s.targetT.a[i]<=Math.min(a.t,hi+95);i++) {
            if (s.targetId.a[i] != a.targetId) continue;
            long t = s.targetT.a[i];
            int m = prefix < 0 ? CombatFeatures.lastPos(s,t) : applied(s,a.moves,t,prefix);
            if (m < 0 || t-s.moveT.a[m] > 150 || s.targetHW.a[i] <= 0) return 0;
            double tx = s.moveX.a[m]+s.targetDX.a[i]-a.eyeX, tz = s.moveZ.a[m]+s.targetDZ.a[i]-a.eyeZ;
            double w = s.targetHW.a[i];
            if (count > 0) {
                if (t-last < 20 || t-last > 95 || Math.hypot(tx-x,tz-z) > .55 || Math.abs(w-half) > .01) return 0;
                if (last <= hi && t >= lo) {
                    double dx=tx-x, dz=tz-z;
                    double f=-(x*dx+z*dz)/Math.max(1e-15,dx*dx+dz*dz);
                    double left = Math.max(0,(lo-last)/(double)(t-last));
                    double right = Math.min(1,(hi-last)/(double)(t-last));
                    f = Math.max(left,Math.min(right,f));
                    min = Math.min(min,Math.hypot(x+dx*f,z+dz*f));
                    // A corner may cross the ray between snapshots. Projecting to XZ
                    // and taking the larger width can only shorten a valid hit.
                    first = Math.min(first, projectedEntry(x+left*dx, z+left*dz, x+right*dx, z+right*dz,
                            Math.max(half,w), lookX, lookZ));
                    if (last <= lo) covered = true;
                }
            }
            x = tx; z = tz; half = w; last = t; count++;
            if (t >= hi) break;
        }
        if (!covered || last < hi || count < 3 || now < 1 || Math.abs(now-min) > .85) return 0;
        // Translate the surface distance back to the observed interval. Retain the
        // more conservative of the recorded and reconstructed radial distances.
        double radial = Math.min(min-half, a.distance+min-now)-range;
        if (radial <= 0) return radial;
        // No intersection in this interval is not evidence of extra reach.
        return Double.isFinite(first) ? Math.min(radial, first-range) : 0;
    }

    public static void analyze(SessionData s,FeatureSet out) {
        analyze(s,out,CombatFeatures.teleportTimes(s),CombatFeatures.attackTimes(s),null,null);
    }

    static void analyze(SessionData s,FeatureSet out,Prim.Longs resets,Prim.Longs attackTimes,double[] opening,double[] errors) {
        long judged=0,miss=0,back=0,edge=0,tracked=0,previous=Long.MIN_VALUE;
        var bursts = new CombatBursts(s.attacks.size(),out);
        var ray = new Ray();
        var track = new Track();
        for(int i=0;i<s.attacks.size();i++) {
            var a=s.attacks.get(i);
            // Public predictions include the diagnostic centre angle. Feature
            // extraction uses the separate historical aim measurement below.
            var r=predict(s,a,ray,track,false);
            if(a.has(dev.bastionac.telemetry.SessionWriter.Attack.F_PLAYER)
                    || (r.history && Double.isFinite(r.distance) && a.ping <= CombatFeatures.REACH_MAX_PING)) {
                CombatFeatures.reachOver(out,a,r,opening==null?CombatFeatures.opened(s,a):opening[i]);
            }
            if (r.history && CombatBursts.reliable(s,a,resets)) {
                if (a.t >= previous + 250 && r.range <= 3) {
                    tracked++;
                    previous = a.t;
                    if (r.trailingOnly) {
                        edge++;
                        out.moment("cmb.trailing_view",a.t);
                    }
                }
                double error = a.distance > 1.5 ? (errors==null?CombatFeatures.lagCompensatedError(s,a):errors[i]) : Double.NaN;
                bursts.add(a, excess(s,a,r), error);
            } else bursts.reset();
            if(!r.history||a.ping>1000||PacketFeatures.anyIn(s.tpSentT,a.t-1000,a.t+200))continue;
            judged++;
            if(r.miss>.10) {miss++;out.moment("cmb.hitbox_miss",a.t);}
            if(r.backtrack) {back++;out.moment("cmb.backtrack",a.t);}
        }
        bursts.finish();
        out.rate("cmb.trailing_view",edge,tracked);
        out.rate("cmb.hitbox_miss",miss,judged);out.rate("cmb.backtrack",back,judged);
        kinematics(s,out,resets,attackTimes);
    }
    public record Phase(double velocity,double acceleration,double jerk) {}
    public static Phase phase(double delta,double previousVelocity,double previousAcceleration,double seconds) {
        double velocity=delta/seconds,acceleration=(velocity-previousVelocity)/seconds;
        return new Phase(velocity,acceleration,(acceleration-previousAcceleration)/seconds);
    }
    private static void kinematics(SessionData s,FeatureSet out,Prim.Longs resets,Prim.Longs attackTimes) {
        int last=-1,history=0;double v=0,acc=0,previousDelta=0;long snap=0,judged=0;
        int[] bins=new int[16];int n=0;
        boolean clocked=s.protocol>=768;
        for(int next=0;next<s.moveT.n;) {
            int i=next++;
            if((s.moveFlags.a[i]&MV_LOOK)==0)continue;
            // A position-only packet can separate two looks in the same tick.
            // Take the last look, retaining its own timestamp for the guards.
            if(clocked) {
                int tick=s.moveTick.a[i];
                while(next<s.moveT.n&&s.moveTick.a[next]==tick) {
                    if((s.moveFlags.a[next]&MV_LOOK)!=0)i=next;
                    next++;
                }
            }
            long time=s.moveT.a[i];
            boolean contiguous=last>=0&&(clocked?s.moveTick.a[i]-s.moveTick.a[last]==1:
                    time>s.moveT.a[last]&&time-s.moveT.a[last]<=100);
            boolean combat=!PacketFeatures.anyIn(resets,time-1500,time+200)
                    &&!PacketFeatures.anyIn(s.vehicleT,time-200,time+200)
                    &&PacketFeatures.anyIn(attackTimes,time-2500,time+2500);
            if(contiguous&&combat) {
                double delta=CombatFeatures.wrap(s.moveYaw.a[i]-s.moveYaw.a[last]);
                // TCP burst arrival intervals are not camera time. Client tick indices
                // preserve the angular derivatives through a released packet queue.
                var p=phase(delta,v,acc,.05);
                // A third difference requires four observed headings. Neither
                // velocity nor acceleration is known on entry to a new run.
                if(history>=2)out.sample("cmb.angular_jerk",Math.abs(p.jerk));
                else history++;
                v=p.velocity;acc=p.acceleration;
                judged++;
                if(Math.abs(delta)>25&&delta*previousDelta<0&&Math.abs(delta+previousDelta)<1) {snap++;out.moment("cmb.snap_back",s.moveT.a[i]);}
                previousDelta=delta;
                if(Math.abs(delta)>.01) {
                    bins[Math.min(15,(int)(Math.log1p(Math.abs(delta)*2)/Math.log(2)*2))]++;n++;
                    // Disjoint blocks provide one supported entropy estimate per
                    // 128 actual turns, rather than repeating a session statistic.
                    if(n==128) {
                        double entropy=0;
                        for(int b:bins)if(b>0) {double probability=(double)b/n;entropy-=probability*Math.log(probability)/Math.log(2);}
                        out.sample("cmb.step_entropy",entropy);
                        java.util.Arrays.fill(bins,0);n=0;
                    }
                }
            } else {
                history=0;v=acc=0;java.util.Arrays.fill(bins,0);n=0;
                // Keep a sharp entry jump across an idle camera pause so a next-tick
                // symmetric snap-back is still caught without disturbing angular_jerk/judged.
                if(last>=0&&combat) {
                    double entryDelta=CombatFeatures.wrap(s.moveYaw.a[i]-s.moveYaw.a[last]);
                    previousDelta=Math.abs(entryDelta)>25?entryDelta:0;
                } else {
                    previousDelta=0;
                }
            }
            last=i;
        }
        out.rate("cmb.snap_back",snap,judged);
    }
}
