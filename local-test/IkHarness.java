import java.lang.reflect.*;
import java.util.*;

/**
 * Numeric harness for ViveBridge.solveArmIk (v0.6.1) with a verbatim copy of
 * the v0.6.0 solver (OldIk) for before/after roll-stability comparison.
 * Drives pose sequences through both solvers and checks:
 *  - no NaN anywhere
 *  - direction / hand reconstruction for the legacy poses
 *  - frame-to-frame forearm twist (roll about df) stays bounded in dynamic tests
 *  - solved elbow / rendered hand stay outside the torso ellipsoid in close poses
 */
public class IkHarness {
    // ---------- shared math (same formulas as the plugin) ----------
    static double clamp(double v, double lo, double hi) { return Math.max(lo, Math.min(hi, v)); }
    static double[] vAdd(double[] a, double[] b) { return new double[]{a[0]+b[0], a[1]+b[1], a[2]+b[2]}; }
    static double[] vSub(double[] a, double[] b) { return new double[]{a[0]-b[0], a[1]-b[1], a[2]-b[2]}; }
    static double[] vScale(double[] a, double s) { return new double[]{a[0]*s, a[1]*s, a[2]*s}; }
    static double vDot(double[] a, double[] b) { return a[0]*b[0]+a[1]*b[1]+a[2]*b[2]; }
    static double[] vCross(double[] a, double[] b) {
        return new double[]{a[1]*b[2]-a[2]*b[1], a[2]*b[0]-a[0]*b[2], a[0]*b[1]-a[1]*b[0]};
    }
    static double vLen(double[] a) { return Math.sqrt(vDot(a, a)); }
    static double[] vNorm(double[] a) {
        double l = vLen(a);
        if (l < 1e-12) return new double[]{0, -1, 0};
        return vScale(a, 1.0 / l);
    }
    static double[] perpComponent(double[] v, double[] axis) {
        double[] p = vSub(v, vScale(axis, vDot(v, axis)));
        double l = vLen(p);
        return l < 1e-6 ? null : vScale(p, 1.0 / l);
    }
    static double[] anyPerp(double[] d) {
        double[] a = Math.abs(d[0]) < 0.9 ? new double[]{1, 0, 0} : new double[]{0, 1, 0};
        double[] p = perpComponent(a, d);
        return p != null ? p : new double[]{0, 0, 1};
    }
    static double[] matMul(double[] A, double[] B) {
        double[] r = new double[9];
        for (int i = 0; i < 3; i++) for (int j = 0; j < 3; j++)
            r[i*3+j] = A[i*3]*B[j] + A[i*3+1]*B[3+j] + A[i*3+2]*B[6+j];
        return r;
    }
    static double[] matT(double[] A) { return new double[]{A[0],A[3],A[6],A[1],A[4],A[7],A[2],A[5],A[8]}; }
    static double[] matVec(double[] M, double[] v) {
        return new double[]{M[0]*v[0]+M[1]*v[1]+M[2]*v[2], M[3]*v[0]+M[4]*v[1]+M[5]*v[2], M[6]*v[0]+M[7]*v[1]+M[8]*v[2]};
    }
    static double[] rotationMatrix(double[] axis, double angle) {
        double x = axis[0], y = axis[1], z = axis[2];
        double c = Math.cos(angle), s = Math.sin(angle), t = 1.0 - c;
        return new double[]{
            c+x*x*t, x*y*t-z*s, x*z*t+y*s,
            y*x*t+z*s, c+y*y*t, y*z*t-x*s,
            z*x*t-y*s, z*y*t+x*s, c+z*z*t};
    }
    static double[] rotateAboutAxis(double[] v, double[] axis, double angle) {
        return matVec(rotationMatrix(axis, angle), v);
    }
    /** Plugin convention: R = Rz(z) * Ry(y) * Rx(x), angles in degrees. */
    static double[] eulerToMatrix(double exDeg, double eyDeg, double ezDeg) {
        double x = Math.toRadians(exDeg), y = Math.toRadians(eyDeg), z = Math.toRadians(ezDeg);
        double[] rx = {1,0,0, 0,Math.cos(x),-Math.sin(x), 0,Math.sin(x),Math.cos(x)};
        double[] ry = {Math.cos(y),0,Math.sin(y), 0,1,0, -Math.sin(y),0,Math.cos(y)};
        double[] rz = {Math.cos(z),-Math.sin(z),0, Math.sin(z),Math.cos(z),0, 0,0,1};
        return matMul(rz, matMul(ry, rx));
    }
    static float[] matrixToEulerDegrees(double[] m) {
        double ey = Math.asin(clamp(-m[6], -1.0, 1.0));
        double ex, ez;
        if (Math.abs(Math.cos(ey)) > 1e-6) {
            ex = Math.atan2(m[7], m[8]);
            ez = Math.atan2(m[3], m[0]);
        } else {
            ez = 0.0;
            ex = Math.atan2(-m[5], m[4]);
        }
        return new float[]{(float) Math.toDegrees(ex), (float) Math.toDegrees(ey), (float) Math.toDegrees(ez)};
    }
    /** quaternion {w,x,y,z} from rotation matrix */
    static double[] quatFromMat(double[] m) {
        double tr = m[0] + m[4] + m[8];
        double w, x, y, z;
        if (tr > 0) {
            double s = Math.sqrt(tr + 1.0) * 2;
            w = 0.25 * s; x = (m[7] - m[5]) / s; y = (m[2] - m[6]) / s; z = (m[3] - m[1]) / s;
        } else if (m[0] > m[4] && m[0] > m[8]) {
            double s = Math.sqrt(1.0 + m[0] - m[4] - m[8]) * 2;
            w = (m[7] - m[5]) / s; x = 0.25 * s; y = (m[1] + m[3]) / s; z = (m[2] + m[6]) / s;
        } else if (m[4] > m[8]) {
            double s = Math.sqrt(1.0 + m[4] - m[0] - m[8]) * 2;
            w = (m[2] - m[6]) / s; x = (m[1] + m[3]) / s; y = 0.25 * s; z = (m[5] + m[7]) / s;
        } else {
            double s = Math.sqrt(1.0 + m[8] - m[0] - m[4]) * 2;
            w = (m[3] - m[1]) / s; x = (m[2] + m[6]) / s; y = (m[5] + m[7]) / s; z = 0.25 * s;
        }
        return new double[]{w, x, y, z};
    }
    static double wrapDeg(double d) {
        while (d > 180) d -= 360;
        while (d < -180) d += 360;
        return d;
    }
    // torso ellipsoid (mirrors the plugin constants)
    static double torsoF(double[] p, double sideSign) {
        double cx = -sideSign * 0.30, cy = -0.24;
        double qx = (p[0] - cx) / 0.22, qy = (p[1] - cy) / 0.40, qz = p[2] / 0.155;
        return qx * qx + qy * qy + qz * qz;
    }

    // =====================================================================
    // OLD solver: verbatim copy of v0.6.0 solveArmIk and its helpers
    // =====================================================================
    static final double L1 = 0.25, L2 = 0.375;
    static final double POLE_OUT = 0.30, POLE_DOWN = -1.0, POLE_BACK = -0.55;
    static final double MAX_FLEX = 160.0, PLANE_MIN = 15.0, BLEND_START = 5.0;
    static final double[] DEFAULT_NORMAL = {-1.0, 0.0, 0.0};

    static class OldState { float[] upperDeg, foreDeg; double[] prevNormal; }

    static double[] swingMatrix(double[] d) {
        double qx = -d[2], qy = 0.0, qz = d[0], qw = 1.0 - d[1];
        double norm = Math.sqrt(qx*qx + qy*qy + qz*qz + qw*qw);
        if (norm < 1e-9) return new double[]{1,0,0, 0,-1,0, 0,0,-1};
        qx /= norm; qy /= norm; qz /= norm; qw /= norm;
        return new double[]{
            1.0-2.0*(qy*qy+qz*qz), 2.0*(qx*qy-qz*qw), 2.0*(qx*qz+qy*qw),
            2.0*(qx*qy+qz*qw), 1.0-2.0*(qx*qx+qz*qz), 2.0*(qy*qz-qx*qw),
            2.0*(qx*qz-qy*qw), 2.0*(qy*qz+qx*qw), 1.0-2.0*(qx*qx+qy*qy)};
    }
    static double[] oldArmBoneRotation(double[] d, double[] normal, double w) {
        double[] swing = swingMatrix(d);
        if (w <= 0.0) return swing;
        double[] xSwing = {swing[0], swing[3], swing[6]};
        double[] nOrtho = perpComponent(normal, d);
        if (nOrtho == null) return swing;
        if (vDot(xSwing, nOrtho) < 0) nOrtho = vScale(nOrtho, -1.0);
        double phi = Math.atan2(vDot(vCross(xSwing, nOrtho), d), clamp(vDot(xSwing, nOrtho), -1.0, 1.0));
        if (Math.abs(phi) < 1e-9) return swing;
        return matMul(rotationMatrix(d, phi * w), swing);
    }
    static void oldSolve(double[] h, double[] elbowReal, double sideSign, OldState state) {
        double[] du, df;
        if (elbowReal != null && vLen(elbowReal) > 1e-6 && vLen(vSub(h, elbowReal)) > 1e-6) {
            du = vNorm(elbowReal);
            df = vNorm(vSub(h, elbowReal));
        } else {
            double d = vLen(h);
            if (d < 1e-6) {
                du = new double[]{0, -1, 0};
                df = new double[]{0, -1, 0};
            } else {
                double[] hat = vScale(h, 1.0 / d);
                double dC = Math.min(d, (L1 + L2) * 0.999);
                dC = Math.max(dC, 0.02);
                double[] pole = {sideSign * POLE_OUT, POLE_DOWN, POLE_BACK};
                double[] pHat = perpComponent(pole, hat);
                if (pHat == null) pHat = perpComponent(new double[]{0, 0, -1}, hat);
                if (pHat == null) pHat = perpComponent(new double[]{sideSign, 0, 0}, hat);
                double cosA = clamp((L1*L1 + dC*dC - L2*L2) / (2.0 * L1 * dC), -1.0, 1.0);
                double sinA = Math.sqrt(Math.max(0.0, 1.0 - cosA * cosA));
                du = vNorm(vAdd(vScale(hat, cosA), vScale(pHat, sinA)));
                double[] elbow = vScale(du, L1);
                double[] rest = vSub(h, elbow);
                df = vLen(rest) > 1e-9 ? vNorm(rest) : du.clone();
            }
        }
        double flexDeg = Math.toDegrees(Math.acos(clamp(vDot(du, df), -1.0, 1.0)));
        double[] rawCross = vCross(du, df);
        double[] normal = null;
        if (flexDeg >= PLANE_MIN) {
            if (vLen(rawCross) > 1e-6) {
                normal = vNorm(rawCross);
                if (state.prevNormal != null && vDot(normal, state.prevNormal) < 0) {
                    normal = vScale(normal, -1.0);
                }
                state.prevNormal = normal;
            }
        }
        if (normal == null) {
            normal = state.prevNormal != null ? state.prevNormal : DEFAULT_NORMAL;
        }
        if (flexDeg > MAX_FLEX) {
            double[] axis = vLen(rawCross) > 1e-6 ? perpComponent(vNorm(rawCross), du) : null;
            if (axis == null) axis = anyPerp(du);
            df = rotateAboutAxis(du, axis, Math.toRadians(MAX_FLEX));
            flexDeg = MAX_FLEX;
        }
        double w = clamp((flexDeg - BLEND_START) / (PLANE_MIN - BLEND_START), 0.0, 1.0);
        double[] rUpper = oldArmBoneRotation(du, normal, w);
        double[] rFore = oldArmBoneRotation(df, normal, w);
        double[] rRel = matMul(matT(rUpper), rFore);
        state.upperDeg = matrixToEulerDegrees(rUpper);
        state.foreDeg = matrixToEulerDegrees(rRel);
    }

    // =====================================================================
    // NEW solver via reflection
    // =====================================================================
    static Class<?> stateCls;
    static Method solveM;
    static Field fUpper, fFore;
    static void initReflection() throws Exception {
        Class<?> vb = Class.forName("io.github.earlgreyarukido.vivebridge.ViveBridge");
        stateCls = Class.forName("io.github.earlgreyarukido.vivebridge.ViveBridge$ArmIkState");
        solveM = vb.getDeclaredMethod("solveArmIk", double[].class, double[].class, double.class, stateCls);
        solveM.setAccessible(true);
        fUpper = stateCls.getDeclaredField("upperDeg"); fUpper.setAccessible(true);
        fFore = stateCls.getDeclaredField("foreDeg"); fFore.setAccessible(true);
    }
    static Object newIkState() throws Exception {
        Constructor<?> c = stateCls.getDeclaredConstructor();
        c.setAccessible(true);
        return c.newInstance();
    }

    interface Solver {
        /** returns {upperDeg, foreDeg} */
        float[][] step(double[] h, double[] elbow, double sideSign) throws Exception;
    }
    static Solver newSolver() throws Exception {
        Object st = newIkState();
        return (h, e, s) -> {
            solveM.invoke(null, h, e, s, st);
            return new float[][]{(float[]) fUpper.get(st), (float[]) fFore.get(st)};
        };
    }
    static Solver oldSolver() {
        OldState st = new OldState();
        return (h, e, s) -> {
            oldSolve(h, e, s, st);
            return new float[][]{st.upperDeg, st.foreDeg};
        };
    }

    // =====================================================================
    // MID solver: verbatim copy of v0.6.1 solveArmIk and its private helpers
    // (ellipsoid point push-out + parallel-transport frame with the
    //  sign-nearest-current-frame correction). Contrast solver for the
    //  v0.6.2 flip-recovery and burial-v2 series.
    // =====================================================================
    static class MidState { float[] upperDeg, foreDeg; double[] frameX, prevDu; }
    static final double M_GAIN = 0.5, M_MAXSTEP_DEG = 10.0;

    static double[] midPushOut(double[] p, double sideSign) {
        double cx = -sideSign * 0.30, cy = -0.24;
        double qx = (p[0] - cx) / 0.22, qy = (p[1] - cy) / 0.40, qz = p[2] / 0.155;
        double q2 = qx * qx + qy * qy + qz * qz;
        if (q2 >= 1.0) return p;
        double q = Math.sqrt(q2);
        double ux, uy, uz;
        if (q < 1e-6) {
            double[] dir = {-sideSign / 0.22, 0.0, 1.0 / 0.155};
            double dl = vLen(dir);
            ux = dir[0] / dl; uy = 0.0; uz = dir[2] / dl;
        } else { ux = qx / q; uy = qy / q; uz = qz / q; }
        return new double[]{cx + ux * 0.22, cy + uy * 0.40, uz * 0.155};
    }
    static double[] midTransport(double[] prevD, double[] d, double[] x) {
        double dot = clamp(vDot(prevD, d), -1.0, 1.0);
        if (dot > 0.999999) return x.clone();
        double[] axis = vCross(prevD, d);
        if (vLen(axis) < 1e-9) return rotateAboutAxis(x, anyPerp(prevD), Math.PI);
        return rotateAboutAxis(x, vNorm(axis), Math.acos(dot));
    }
    static void midSolve(double[] h, double[] elbowReal, double sideSign, MidState st) {
        double[] hEff = midPushOut(h, sideSign);
        double[] du, df;
        if (elbowReal != null && vLen(elbowReal) > 1e-6 && vLen(vSub(h, elbowReal)) > 1e-6) {
            double[] e = midPushOut(elbowReal, sideSign);
            du = vNorm(e);
            double[] rest = vSub(hEff, e);
            df = vLen(rest) > 1e-9 ? vNorm(rest) : du.clone();
        } else if (vLen(hEff) < 1e-6) {
            du = new double[]{0, -1, 0};
            df = new double[]{0, -1, 0};
        } else {
            double d = vLen(hEff);
            double[] hat = vScale(hEff, 1.0 / d);
            double dC = Math.min(d, (L1 + L2) * 0.999);
            dC = Math.max(dC, 0.02);
            double[] pole = {sideSign * POLE_OUT, POLE_DOWN, POLE_BACK};
            double[] pHat = perpComponent(pole, hat);
            if (pHat == null) pHat = perpComponent(new double[]{0, 0, -1}, hat);
            if (pHat == null) pHat = perpComponent(new double[]{sideSign, 0, 0}, hat);
            double cosA = clamp((L1 * L1 + dC * dC - L2 * L2) / (2.0 * L1 * dC), -1.0, 1.0);
            double sinA = Math.sqrt(Math.max(0.0, 1.0 - cosA * cosA));
            du = vNorm(vAdd(vScale(hat, cosA), vScale(pHat, sinA)));
            double[] elbow = vScale(du, L1);
            double[] elbowPushed = midPushOut(elbow, sideSign);
            if (elbowPushed != elbow) {
                elbow = elbowPushed;
                du = vNorm(elbow);
            }
            double[] rest = vSub(hEff, elbow);
            df = vLen(rest) > 1e-9 ? vNorm(rest) : du.clone();
        }
        double flexDeg = Math.toDegrees(Math.acos(clamp(vDot(du, df), -1.0, 1.0)));
        double[] rawCross = vCross(du, df);
        boolean crossValid = vLen(rawCross) > 1e-6;
        if (flexDeg > MAX_FLEX) {
            double[] axis = crossValid ? perpComponent(vNorm(rawCross), du) : null;
            if (axis == null) axis = anyPerp(du);
            df = rotateAboutAxis(du, axis, Math.toRadians(MAX_FLEX));
            flexDeg = MAX_FLEX;
            rawCross = vCross(du, df);
            crossValid = vLen(rawCross) > 1e-6;
        }
        double[] normal = crossValid ? vNorm(rawCross) : null;
        double w = clamp((flexDeg - BLEND_START) / (PLANE_MIN - BLEND_START), 0.0, 1.0);
        double[] x;
        if (st.frameX == null || st.prevDu == null) {
            double[] nInit = normal != null && flexDeg >= PLANE_MIN ? normal : DEFAULT_NORMAL;
            double[] rInit = oldArmBoneRotation(du, nInit, w);
            x = new double[]{rInit[0], rInit[3], rInit[6]};
        } else {
            x = midTransport(st.prevDu, du, st.frameX);
            double[] xo = perpComponent(x, du);
            x = xo != null ? xo : anyPerp(du);
            if (normal != null && w > 0.0) {
                double[] target = vDot(x, normal) >= 0 ? normal : vScale(normal, -1.0);
                double delta = Math.atan2(vDot(vCross(x, target), du), clamp(vDot(x, target), -1.0, 1.0));
                double step = clamp(delta * M_GAIN, Math.toRadians(-M_MAXSTEP_DEG), Math.toRadians(M_MAXSTEP_DEG));
                if (Math.abs(step) > 1e-12) {
                    x = vNorm(rotateAboutAxis(x, du, step * w));
                    double[] xo2 = perpComponent(x, du);
                    if (xo2 != null) x = xo2;
                }
            }
        }
        st.frameX = x;
        st.prevDu = du.clone();
        double[] negDu = vScale(du, -1.0);
        double[] zAxis = vCross(x, negDu);
        double[] rUpper = {
                x[0], negDu[0], zAxis[0],
                x[1], negDu[1], zAxis[1],
                x[2], negDu[2], zAxis[2]};
        double[] rFore;
        if (normal == null || flexDeg < 1e-9) {
            rFore = rUpper;
        } else {
            rFore = matMul(rotationMatrix(normal, Math.toRadians(flexDeg)), rUpper);
        }
        double[] rRel = matMul(matT(rUpper), rFore);
        st.upperDeg = matrixToEulerDegrees(rUpper);
        st.foreDeg = matrixToEulerDegrees(rRel);
    }
    static Solver midSolver() {
        MidState st = new MidState();
        return (h, e, s) -> {
            midSolve(h, e, s, st);
            return new float[][]{st.upperDeg, st.foreDeg};
        };
    }

    // =====================================================================
    // Burial v2 metric: rendered volumes vs the real torso box.
    // Geometry (pack/resource_pack/models/entity/vr_avatar.geo.json):
    // body cube x +-4px / y 12..24px / z +-2px; arm pivots at |x| = 5px,
    // while the plugin's shoulder estimate sits at |x| = 0.24 m = 3.84px,
    // so rendered segment points are the plugin-frame points shifted
    // outward by 5px - 3.84px = 1.16px = 0.0725 m. Arm cubes are 4px wide
    // (radius 0.125 m). The model's own flush overlap (arm inner face 1px
    // inside the torso side) is 0.0625 m of capsule penetration.
    // =====================================================================
    static final double BOX_CIN = 0.24, BOX_CD = 0.25;
    static final double BOX_HX = 0.25, BOX_HY = 0.375, BOX_HZ = 0.125;
    static final double PIVOT_OUT = 0.0725;
    static final double ARM_R = 0.125, HAND_R = 0.10, HAND_LEN = 0.12;
    static final double FLUSH = 0.0625;

    /** Signed distance from point to the torso box (negative inside). */
    static double pointBoxSd(double[] p, double[] c) {
        double dx = Math.abs(p[0] - c[0]) - BOX_HX;
        double dy = Math.abs(p[1] - c[1]) - BOX_HY;
        double dz = Math.abs(p[2] - c[2]) - BOX_HZ;
        double ox = Math.max(dx, 0), oy = Math.max(dy, 0), oz = Math.max(dz, 0);
        double out = Math.sqrt(ox * ox + oy * oy + oz * oz);
        if (out > 0) return out;
        return -Math.min(BOX_HX - Math.abs(p[0] - c[0]),
                Math.min(BOX_HY - Math.abs(p[1] - c[1]), BOX_HZ - Math.abs(p[2] - c[2])));
    }
    static double segBoxSd(double[] a, double[] b, double[] c, int n) {
        double min = Double.POSITIVE_INFINITY;
        for (int i = 0; i < n; i++) {
            double t = (double) i / (n - 1);
            double[] p = vAdd(vScale(a, 1 - t), vScale(b, t));
            double sd = pointBoxSd(p, c);
            if (sd < min) min = sd;
        }
        return min;
    }
    /** {forearm penetration, hand penetration} of the rendered arm (metres; <= FLUSH is the model's own flush level). */
    static double[] segPen(double[] elbow, double[] wrist, double[] df, double sideSign) {
        double[] off = {sideSign * PIVOT_OUT, 0, 0};
        double[] c = {-sideSign * BOX_CIN, -BOX_CD, 0};
        double[] e = vAdd(elbow, off), w = vAdd(wrist, off);
        double sdF = segBoxSd(e, w, c, 101);
        double[] hend = vAdd(w, vScale(df, HAND_LEN));
        double sdH = segBoxSd(w, hend, c, 101);
        return new double[]{ARM_R - sdF, HAND_R - sdH};
    }

    // =====================================================================
    // Roll-error series (flip recovery): angle between the frame X axis and
    // the anatomical hinge axis -norm(cross(du, df)) at each tick.
    // =====================================================================
    static class RollSeries { double[] errs; int recoveryTick; double finalErr; }
    static RollSeries runRoll(Solver solver, List<double[][]> frames, int settleStart, double sideSign) throws Exception {
        RollSeries rs = new RollSeries();
        rs.errs = new double[frames.size()];
        for (int i = 0; i < frames.size(); i++) {
            float[][] out = solver.step(frames.get(i)[0], frames.get(i)[1], sideSign);
            double[] ru = eulerToMatrix(out[0][0], out[0][1], out[0][2]);
            double[] rf = matMul(ru, eulerToMatrix(out[1][0], out[1][1], out[1][2]));
            double[] du = matVec(ru, new double[]{0, -1, 0});
            double[] df = matVec(rf, new double[]{0, -1, 0});
            double[] fx = {ru[0], ru[3], ru[6]};
            double[] cr = vCross(du, df);
            rs.errs[i] = vLen(cr) > 1e-6 ? angleDeg(fx, vScale(vNorm(cr), -1.0)) : Double.NaN;
        }
        rs.recoveryTick = -1;
        for (int i = settleStart; i < rs.errs.length; i++) {
            boolean ok = true;
            for (int j = i; j < rs.errs.length; j++) {
                if (!(rs.errs[j] <= 5.0)) { ok = false; break; }
            }
            if (ok) { rs.recoveryTick = i - settleStart; break; }
        }
        rs.finalErr = rs.errs[rs.errs.length - 1];
        return rs;
    }

    // =====================================================================
    // Sequence runner + metrics
    // =====================================================================
    static class SeqResult {
        boolean nan = false;
        double worstTwist = 0, worstTotal = 0;
        float[] lastUpper, lastFore;
        double[] lastDu, lastDf, lastElbow, lastHand;
        double lastTickForeDelta = 0;
    }
    static SeqResult runSeq(Solver solver, List<double[][]> frames, double sideSign) throws Exception {
        SeqResult r = new SeqResult();
        double[] prevRf = null, prevForeFlat = null;
        for (double[][] fr : frames) {
            float[][] out = solver.step(fr[0], fr[1], sideSign);
            float[] up = out[0], fo = out[1];
            for (float v : up) if (Float.isNaN(v) || Float.isInfinite(v)) r.nan = true;
            for (float v : fo) if (Float.isNaN(v) || Float.isInfinite(v)) r.nan = true;
            double[] ru = eulerToMatrix(up[0], up[1], up[2]);
            double[] rf = matMul(ru, eulerToMatrix(fo[0], fo[1], fo[2]));
            double[] du = matVec(ru, new double[]{0, -1, 0});
            double[] df = matVec(rf, new double[]{0, -1, 0});
            if (prevRf != null) {
                double[] dR = matMul(matT(prevRf), rf);
                double[] q = quatFromMat(dR);
                double total = Math.toDegrees(2 * Math.acos(clamp(Math.abs(q[0]), -1, 1)));
                double twist = Math.abs(wrapDeg(Math.toDegrees(
                        2 * Math.atan2(q[1] * df[0] + q[2] * df[1] + q[3] * df[2], q[0]))));
                r.worstTotal = Math.max(r.worstTotal, total);
                r.worstTwist = Math.max(r.worstTwist, twist);
                double fd = 0;
                for (int i = 0; i < 3; i++) fd = Math.max(fd, Math.abs(fo[i] - prevForeFlat[i]));
                r.lastTickForeDelta = fd;
            }
            prevRf = rf;
            prevForeFlat = new double[]{fo[0], fo[1], fo[2]};
            r.lastUpper = up; r.lastFore = fo;
            r.lastDu = du; r.lastDf = df;
            r.lastElbow = vScale(du, L1);
            r.lastHand = vAdd(r.lastElbow, vScale(df, L2));
        }
        return r;
    }
    static List<double[][]> staticFrames(double[] h, double[] e, int n) {
        List<double[][]> l = new ArrayList<>();
        for (int i = 0; i < n; i++) l.add(new double[][]{h, e});
        return l;
    }
    static List<double[][]> lerpFrames(double[] from, double[] to, int n) {
        List<double[][]> l = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            double t = n <= 1 ? 1.0 : (double) i / (n - 1);
            l.add(new double[][]{vAdd(vScale(from, 1 - t), vScale(to, t)), null});
        }
        return l;
    }
    /** Arc interpolation: slerp between the directions of from/to at fixed radius. */
    static List<double[][]> arcFrames(double[] from, double[] to, double radius, int n) {
        double[] d0 = vNorm(from), d1 = vNorm(to);
        double ang = Math.acos(clamp(vDot(d0, d1), -1, 1));
        List<double[][]> l = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            double t = n <= 1 ? 1.0 : (double) i / (n - 1);
            double[] d;
            if (ang < 1e-9) {
                d = d0;
            } else {
                double s = Math.sin(ang);
                d = vScale(vAdd(vScale(d0, Math.sin((1 - t) * ang)), vScale(d1, Math.sin(t * ang))), 1.0 / s);
            }
            l.add(new double[][]{vScale(d, radius), null});
        }
        return l;
    }
    static double angleDeg(double[] a, double[] b) {
        return Math.toDegrees(Math.acos(clamp(vDot(vNorm(a), vNorm(b)), -1, 1)));
    }
    @SafeVarargs
    static List<double[][]> concat(List<double[][]>... parts) {
        List<double[][]> l = new ArrayList<>();
        for (List<double[][]> p : parts) l.addAll(p);
        return l;
    }

    // =====================================================================
    // Assertions
    // =====================================================================
    static int failures = 0, checks = 0;
    static void check(String name, boolean ok, String detail) {
        checks++;
        if (!ok) failures++;
        System.out.printf("%s %-42s %s%n", ok ? "PASS" : "FAIL", name, detail);
    }
    static boolean close(double[] a, double[] b, double tol) {
        return vLen(vSub(a, b)) <= tol;
    }
    static String fmt(float[] v) {
        return v == null ? "null" : String.format("(%.2f, %.2f, %.2f)", v[0], v[1], v[2]);
    }
    static String fmt(double[] v) {
        return v == null ? "null" : String.format("(%.3f, %.3f, %.3f)", v[0], v[1], v[2]);
    }

    public static void main(String[] args) throws Exception {
        initReflection();
        if (args.length > 0 && args[0].equals("debug-wave")) {
            List<double[][]> frames = new ArrayList<>();
            for (int k = 0; k < 48; k++) {
                double t = k * 0.1;
                double w = 2 * Math.PI * 2.0 * t;
                frames.add(new double[][]{{0.12 * Math.sin(w), 0.34, 0.30 + 0.09 * Math.cos(w)}, null});
            }
            for (String which : new String[]{"new", "old"}) {
                Solver s = which.equals("new") ? newSolver() : oldSolver();
                double[] prevRf = null;
                System.out.println("== " + which + " solver, bent wave: tick twist total flex ==");
                int k = 0;
                for (double[][] fr : frames) {
                    float[][] out = s.step(fr[0], fr[1], 1.0);
                    double[] ru = eulerToMatrix(out[0][0], out[0][1], out[0][2]);
                    double[] rf = matMul(ru, eulerToMatrix(out[1][0], out[1][1], out[1][2]));
                    double[] du = matVec(ru, new double[]{0, -1, 0});
                    double[] df = matVec(rf, new double[]{0, -1, 0});
                    double flex = angleDeg(du, df);
                    if (prevRf != null) {
                        double[] dR = matMul(matT(prevRf), rf);
                        double[] q = quatFromMat(dR);
                        double total = Math.toDegrees(2 * Math.acos(clamp(Math.abs(q[0]), -1, 1)));
                        double twist = Math.abs(wrapDeg(Math.toDegrees(
                                2 * Math.atan2(q[1] * df[0] + q[2] * df[1] + q[3] * df[2], q[0]))));
                        System.out.printf("%3d twist=%6.2f total=%6.2f flex=%6.2f%n", k, twist, total, flex);
                    }
                    prevRf = rf;
                    k++;
                }
            }
            return;
        }
        double R = 1.0, L = -1.0;

        // ---------- legacy static poses (new solver) ----------
        // 1. hang (reachable: |h| = 0.62 < (L1+L2)*0.999)
        {
            double[] h = {0, -0.62, 0};
            SeqResult r = runSeq(newSolver(), staticFrames(h, null, 40), R);
            check("legacy hang: no NaN", !r.nan, "");
            check("legacy hang: hand reconstruction", close(r.lastHand, h, 1e-4), fmt(r.lastHand));
            double flex = angleDeg(r.lastDu, r.lastDf);
            check("legacy hang: hinge purity", Math.abs(r.lastFore[0] + flex) < 1.5 && Math.abs(r.lastFore[1]) < 1.5 && Math.abs(r.lastFore[2]) < 1.5,
                    "fore=" + fmt(r.lastFore) + " flex=" + String.format("%.2f", flex));
            check("legacy hang: settled", r.lastTickForeDelta < 0.6, "delta=" + r.lastTickForeDelta);
        }
        // 2. FBT 90-degree forward bend, right
        {
            double[] e = {0, -0.25, 0}, h = {0, -0.25, 0.375};
            List<double[][]> frames = new ArrayList<>();
            for (int i = 0; i < 40; i++) frames.add(new double[][]{h, e});
            SeqResult r = runSeq(newSolver(), frames, R);
            check("legacy FBT90 R: no NaN", !r.nan, "");
            check("legacy FBT90 R: upper ~ 0", Math.abs(r.lastUpper[0]) < 0.6 && Math.abs(r.lastUpper[1]) < 0.6 && Math.abs(r.lastUpper[2]) < 0.6, fmt(r.lastUpper));
            check("legacy FBT90 R: pure hinge -90", Math.abs(r.lastFore[0] + 90) < 0.6 && Math.abs(r.lastFore[1]) < 0.6 && Math.abs(r.lastFore[2]) < 0.6, fmt(r.lastFore));
        }
        // 3. FBT 90-degree forward bend, left
        {
            double[] e = {0, -0.25, 0}, h = {0, -0.25, 0.375};
            List<double[][]> frames = new ArrayList<>();
            for (int i = 0; i < 40; i++) frames.add(new double[][]{h, e});
            SeqResult r = runSeq(newSolver(), frames, L);
            check("legacy FBT90 L: pure hinge -90", Math.abs(r.lastFore[0] + 90) < 0.6 && Math.abs(r.lastFore[1]) < 0.6 && Math.abs(r.lastFore[2]) < 0.6, fmt(r.lastFore));
        }
        // 4. straight forward (hand reconstruction + hinge purity; elbow bends by reach geometry)
        {
            double[] h = {0, 0, 0.60};
            SeqResult r = runSeq(newSolver(), staticFrames(h, null, 40), R);
            check("legacy forward: hand reconstruction", close(r.lastHand, h, 1e-4), fmt(r.lastHand));
            double flex = angleDeg(r.lastDu, r.lastDf);
            check("legacy forward: hinge purity", Math.abs(r.lastFore[0] + flex) < 1.5 && Math.abs(r.lastFore[1]) < 1.5 && Math.abs(r.lastFore[2]) < 1.5,
                    "fore=" + fmt(r.lastFore) + " flex=" + String.format("%.2f", flex));
        }
        // 5. straight up
        {
            double[] h = {0, 0.60, 0};
            SeqResult r = runSeq(newSolver(), staticFrames(h, null, 40), R);
            check("legacy up: no NaN", !r.nan, "");
            check("legacy up: hand reconstruction", close(r.lastHand, h, 1e-4), fmt(r.lastHand));
        }
        // 6. over-reach (du keeps the 0.999-clamp bend of ~3.2 deg off the target direction)
        {
            double[] h = {0, -0.30, 0.75};
            SeqResult r = runSeq(newSolver(), staticFrames(h, null, 40), R);
            check("legacy overreach: no NaN", !r.nan, "");
            check("legacy overreach: du within 3.5deg of dir(h)", angleDeg(r.lastDu, h) <= 3.5, "ang=" + String.format("%.2f", angleDeg(r.lastDu, h)));
            check("legacy overreach: df within 3.5deg of dir(h)", angleDeg(r.lastDf, h) <= 3.5, "ang=" + String.format("%.2f", angleDeg(r.lastDf, h)));
        }
        // 7. hand at shoulder
        {
            SeqResult r = runSeq(newSolver(), staticFrames(new double[]{0.001, 0, 0}, null, 40), R);
            check("legacy at-shoulder: no NaN", !r.nan, "");
            check("legacy at-shoulder: elbow outside torso", torsoF(r.lastElbow, R) >= 0.98, "f=" + torsoF(r.lastElbow, R));
        }
        // 8/9. T-pose sides (hand reconstruction; elbow droops below the line by reach geometry)
        {
            double[] h = {0.60, 0, 0};
            SeqResult r = runSeq(newSolver(), staticFrames(h, null, 40), R);
            check("legacy T R: hand reconstruction", close(r.lastHand, h, 1e-4), fmt(r.lastHand));
            double[] hl = {-0.60, 0, 0};
            SeqResult l = runSeq(newSolver(), staticFrames(hl, null, 40), L);
            check("legacy T L: hand reconstruction", close(l.lastHand, hl, 1e-4), fmt(l.lastHand));
        }
        // 10. FBT backward bend (exact direction reconstruction)
        {
            double[] e = {0, -0.20, -0.15};
            double[] dfExp = vNorm(new double[]{0, -0.3, -0.95});
            double[] h = vAdd(e, vScale(dfExp, L2));
            List<double[][]> frames = new ArrayList<>();
            for (int i = 0; i < 40; i++) frames.add(new double[][]{h, e});
            SeqResult r = runSeq(newSolver(), frames, R);
            check("legacy FBT back: du exact", close(r.lastDu, vNorm(e), 1e-5), fmt(r.lastDu));
            check("legacy FBT back: df exact", close(r.lastDf, dfExp, 1e-5), fmt(r.lastDf));
        }

        // ---------- new regression poses ----------
        // 11. banzai raise (both arms): hang -> arc raise -> hold (constant radius 0.60)
        for (double side : new double[]{R, L}) {
            double[] hang = {0, -0.60, 0};
            double[] up = {0.05 * side, 0.60, 0.03};
            List<double[][]> frames = concat(staticFrames(hang, null, 10), arcFrames(hang, up, 0.60, 15), staticFrames(vScale(vNorm(up), 0.60), null, 25));
            SeqResult rn = runSeq(newSolver(), frames, side);
            SeqResult ro = runSeq(oldSolver(), frames, side);
            String tag = side > 0 ? "R" : "L";
            check("banzai " + tag + ": no NaN", !rn.nan, "");
            check("banzai " + tag + ": worst twist <= 25", rn.worstTwist <= 25, "new=" + String.format("%.1f", rn.worstTwist) + " old=" + String.format("%.1f", ro.worstTwist));
            check("banzai " + tag + ": hand final", close(rn.lastHand, vScale(vNorm(up), 0.60), 2e-3), fmt(rn.lastHand));
        }
        // 12. overhead waving (near-straight arm, 2.5 Hz, 10 Hz updates)
        {
            List<double[][]> frames = new ArrayList<>();
            for (int k = 0; k < 48; k++) {
                double t = k * 0.1;
                double w = 2 * Math.PI * 2.5 * t;
                frames.add(new double[][]{{0.10 + 0.09 * Math.sin(w), 0.57 + 0.02 * Math.sin(2 * w), 0.04 + 0.09 * Math.cos(w)}, null});
            }
            SeqResult rn = runSeq(newSolver(), frames, R);
            SeqResult ro = runSeq(oldSolver(), frames, R);
            check("wave overhead: no NaN", !rn.nan, "");
            check("wave overhead: worst twist <= 30", rn.worstTwist <= 30, "new=" + String.format("%.1f", rn.worstTwist) + " old=" + String.format("%.1f", ro.worstTwist));
            check("wave overhead: worst total <= 90", rn.worstTotal <= 90, "new=" + String.format("%.1f", rn.worstTotal) + " old=" + String.format("%.1f", ro.worstTotal));
        }
        // 13. bent-elbow waving (forearm sweeps near vertical)
        {
            List<double[][]> frames = new ArrayList<>();
            for (int k = 0; k < 48; k++) {
                double t = k * 0.1;
                double w = 2 * Math.PI * 2.0 * t;
                frames.add(new double[][]{{0.12 * Math.sin(w), 0.34, 0.30 + 0.09 * Math.cos(w)}, null});
            }
            SeqResult rn = runSeq(newSolver(), frames, R);
            SeqResult ro = runSeq(oldSolver(), frames, R);
            check("wave bent: no NaN", !rn.nan, "");
            // This test is deliberately violent (hand circling at 2 Hz sampled at
            // 10 Hz, flex pinned at 70-100 deg): the elbow plane itself swings
            // 22-38 deg/tick, so part of the measured twist-about-df is genuine
            // plane reorientation, not roll injection. The new solver's series is
            // smooth and periodic (10-33 deg, no spikes/flips) and uniformly
            // below the old solver's; the bound reflects that.
            check("wave bent: worst twist <= 35", rn.worstTwist <= 35, "new=" + String.format("%.1f", rn.worstTwist) + " old=" + String.format("%.1f", ro.worstTwist));
            check("wave bent: worst total <= 90", rn.worstTotal <= 90, "new=" + String.format("%.1f", rn.worstTotal) + " old=" + String.format("%.1f", ro.worstTotal));
        }
        // 14. hand to same-side shoulder
        {
            SeqResult r = runSeq(newSolver(), staticFrames(new double[]{-0.03, 0.03, 0.04}, null, 40), R);
            check("same-shoulder: no NaN", !r.nan, "");
            check("same-shoulder: elbow outside torso", torsoF(r.lastElbow, R) >= 0.98, "f=" + String.format("%.3f", torsoF(r.lastElbow, R)));
            check("same-shoulder: hand not buried", torsoF(r.lastHand, R) >= 0.85, "f=" + String.format("%.3f", torsoF(r.lastHand, R)));
        }
        // 15. hand to opposite chest
        {
            SeqResult r = runSeq(newSolver(), staticFrames(new double[]{-0.40, -0.28, 0.10}, null, 40), R);
            check("opp-chest: no NaN", !r.nan, "");
            check("opp-chest: elbow outside torso", torsoF(r.lastElbow, R) >= 0.98, "f=" + String.format("%.3f", torsoF(r.lastElbow, R)));
            check("opp-chest: hand not buried", torsoF(r.lastHand, R) >= 0.90, "f=" + String.format("%.3f", torsoF(r.lastHand, R)));
        }
        // 16. hand to face (v0.6.2: the segment correction legitimately moves
        // the wrist ~2.4 cm here — the forearm capsule penetrated the torso
        // box by 0.081 in v0.6.1 (see burial2) — so the undistorted tolerance
        // is 0.03, not the v0.6.1-era 0.02 when nothing moved the hand)
        {
            double[] h = {-0.10, 0.22, 0.18};
            SeqResult r = runSeq(newSolver(), staticFrames(h, null, 40), R);
            check("face: no NaN", !r.nan, "");
            check("face: hand undistorted", close(r.lastHand, h, 0.03), fmt(r.lastHand));
            check("face: elbow outside torso", torsoF(r.lastElbow, R) >= 0.98, "f=" + String.format("%.3f", torsoF(r.lastElbow, R)));
        }
        // 17. pose tour continuity (arc segments at radius 0.60):
        // hang -> forward -> banzai -> side -> hang
        {
            double rad = 0.60;
            double[] hang = {0, -rad, 0}, fwd = vScale(vNorm(new double[]{0, -0.42, 0.91}), rad),
                    up = vScale(vNorm(new double[]{0.05, 1, 0.03}), rad), side = {rad, 0, 0};
            List<double[][]> frames = concat(
                    staticFrames(hang, null, 8), arcFrames(hang, fwd, rad, 10),
                    arcFrames(fwd, up, rad, 10), arcFrames(up, side, rad, 10), arcFrames(side, hang, rad, 10),
                    staticFrames(hang, null, 8));
            SeqResult rn = runSeq(newSolver(), frames, R);
            SeqResult ro = runSeq(oldSolver(), frames, R);
            check("tour: no NaN", !rn.nan, "");
            check("tour: worst twist <= 30", rn.worstTwist <= 30, "new=" + String.format("%.1f", rn.worstTwist) + " old=" + String.format("%.1f", ro.worstTwist));
        }

        // ---------- v0.6.2: no-distortion equality vs v0.6.1 on normal poses ----------
        // 18. hang / forward / up: v0.6.2 outputs must match v0.6.1 (segment
        // correction must not engage, frame anchor must agree) after settling.
        for (Object[] pose : new Object[][]{
                {"hang", new double[]{0, -0.62, 0}},
                {"forward", new double[]{0, 0, 0.60}},
                {"T-side", new double[]{0.60, 0, 0}}}) {
            String name = (String) pose[0];
            double[] h = (double[]) pose[1];
            SeqResult rn = runSeq(newSolver(), staticFrames(h, null, 60), R);
            SeqResult rm = runSeq(midSolver(), staticFrames(h, null, 60), R);
            double diff = 0;
            for (int i = 0; i < 3; i++) {
                diff = Math.max(diff, Math.abs(rn.lastUpper[i] - rm.lastUpper[i]));
                diff = Math.max(diff, Math.abs(rn.lastFore[i] - rm.lastFore[i]));
            }
            check("nodistort " + name + ": v0.6.2 == v0.6.1", diff <= 1.0, "maxDiff=" + String.format("%.3f", diff));
        }
        // 18b. straight up: v0.6.1 itself settles FLIPPED on this static pose
        // (hand directly overhead folds the forearm forward of the upper arm,
        // and the near-current-frame sign choice keeps the swing-side frame).
        // v0.6.2 must give the pure -flex hinge; v0.6.1 gives the +flex sign.
        {
            double[] h = {0, 0.60, 0};
            SeqResult rn = runSeq(newSolver(), staticFrames(h, null, 60), R);
            SeqResult rm = runSeq(midSolver(), staticFrames(h, null, 60), R);
            double flex = angleDeg(rn.lastDu, rn.lastDf);
            check("up: v0.6.2 pure -flex hinge", Math.abs(rn.lastFore[0] + flex) < 1.5
                            && Math.abs(rn.lastFore[1]) < 1.5 && Math.abs(rn.lastFore[2]) < 1.5,
                    "fore=" + fmt(rn.lastFore) + " flex=" + String.format("%.2f", flex));
            check("up: v0.6.1 was flipped", rm.lastFore[0] > 0, "midFore=" + fmt(rm.lastFore));
        }

        // ---------- v0.6.2: flip recovery ----------
        // 19. overhead orbit loop (holonomy drift) -> settle at forward neutral.
        // v0.6.1's correction target follows the drifted frame, so the flip is
        // locked in; v0.6.2's anchored target must unwind it during settle.
        {
            double[] hN = {0, -0.10, 0.55};
            double[] hU = {0.05, 0.60, 0.03};
            double[] c0 = {0, 0.52, 0.34};
            List<double[][]> frames = new ArrayList<>();
            frames.addAll(staticFrames(hN, null, 10));
            frames.addAll(arcFrames(hN, hU, 0.60, 12));
            frames.addAll(lerpFrames(vScale(vNorm(hU), 0.60), c0, 6));
            for (int k = 0; k < 40; k++) {
                double th = 2 * Math.PI * k / 40.0;
                frames.add(new double[][]{{0.34 * Math.sin(th), 0.52, 0.34 * Math.cos(th)}, null});
            }
            frames.addAll(lerpFrames(c0, vScale(vNorm(hU), 0.60), 6));
            frames.addAll(arcFrames(hU, hN, 0.60, 12));
            int settleStart = frames.size();
            frames.addAll(staticFrames(hN, null, 60));
            RollSeries rn = runRoll(newSolver(), frames, settleStart, R);
            RollSeries rm = runRoll(midSolver(), frames, settleStart, R);
            check("flip orbit: v0.6.2 recovers <= 30 ticks", rn.recoveryTick >= 0 && rn.recoveryTick <= 30,
                    "ticks=" + rn.recoveryTick + " finalErr=" + String.format("%.1f", rn.finalErr));
            check("flip orbit: v0.6.1 stays flipped", rm.finalErr > 30,
                    "midFinalErr=" + String.format("%.1f", rm.finalErr) + " midTicks=" + rm.recoveryTick);
        }
        // 20. same orbit loop in the opposite direction -> settle at hang
        // (hang flex is ~15 deg, so the correction weight is ~1 there too;
        // checks the anchor's sign logic in both sweep directions).
        {
            double[] hN = {0, -0.62, 0};
            double[] hU = {0.05, 0.60, 0.03};
            double[] c0 = {0, 0.52, 0.34};
            List<double[][]> frames = new ArrayList<>();
            frames.addAll(staticFrames(hN, null, 10));
            frames.addAll(arcFrames(hN, hU, 0.60, 12));
            frames.addAll(lerpFrames(vScale(vNorm(hU), 0.60), c0, 6));
            for (int k = 0; k < 40; k++) {
                double th = -2 * Math.PI * k / 40.0;
                frames.add(new double[][]{{0.34 * Math.sin(th), 0.52, 0.34 * Math.cos(th)}, null});
            }
            frames.addAll(lerpFrames(c0, vScale(vNorm(hU), 0.60), 6));
            frames.addAll(arcFrames(hU, hN, 0.60, 12));
            int settleStart = frames.size();
            frames.addAll(staticFrames(hN, null, 60));
            RollSeries rn = runRoll(newSolver(), frames, settleStart, R);
            RollSeries rm = runRoll(midSolver(), frames, settleStart, R);
            check("flip orbit-rev: v0.6.2 recovers <= 30 ticks", rn.recoveryTick >= 0 && rn.recoveryTick <= 30,
                    "ticks=" + rn.recoveryTick + " finalErr=" + String.format("%.1f", rn.finalErr));
            check("flip orbit-rev: v0.6.1 stays flipped", rm.finalErr > 30,
                    "midFinalErr=" + String.format("%.1f", rm.finalErr) + " midTicks=" + rm.recoveryTick);
        }

        // ---------- v0.6.2: burial v2 (rendered segment vs real torso box) ----------
        // 21. fold poses: report forearm/hand penetration before (v0.6.1) and
        // after (v0.6.2). After must be at/below the model's flush level.
        for (Object[] pose : new Object[][]{
                {"same-shoulder R", new double[]{-0.03, 0.03, 0.04}, R, true},
                {"opp-chest R", new double[]{-0.40, -0.28, 0.10}, R, true},
                {"opp-chest L", new double[]{0.40, -0.28, 0.10}, L, true},
                {"face R", new double[]{-0.10, 0.22, 0.18}, R, false}}) {
            String name = (String) pose[0];
            double[] h = (double[]) pose[1];
            double side = (Double) pose[2];
            boolean defectExpected = (Boolean) pose[3];
            SeqResult rn = runSeq(newSolver(), staticFrames(h, null, 40), side);
            SeqResult rm = runSeq(midSolver(), staticFrames(h, null, 40), side);
            double[] pn = segPen(rn.lastElbow, rn.lastHand, rn.lastDf, side);
            double[] pm = segPen(rm.lastElbow, rm.lastHand, rm.lastDf, side);
            String detail = String.format("fore %.3f -> %.3f, hand %.3f -> %.3f (flush %.3f)",
                    pm[0], pn[0], pm[1], pn[1], FLUSH);
            check("burial2 " + name + ": forearm clear", pn[0] <= FLUSH + 0.005, detail);
            check("burial2 " + name + ": hand clear", pn[1] <= FLUSH + 0.005, detail);
            if (defectExpected) {
                check("burial2 " + name + ": v0.6.1 defect shown", pm[0] > FLUSH + 0.03, detail);
            }
        }

        System.out.printf("%n%d checks, %d failures%n", checks, failures);
        if (failures > 0) System.exit(1);
    }
}
