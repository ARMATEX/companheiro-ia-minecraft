package com.kxinha.claudecompanion.bot;

/**
 * Where a walking body looks and where it goes, two different things: it looks along the way ahead and turns at the
 * speed of a player, and it presses the keys that take it where it has to be. Looking at the middle of the next cell
 * made it turn right around each time a fall carried it past that middle. Pure: Nav gives it cells and gets a direction.
 */
public final class Rumo {
    /** Degrees a tick. */
    public static final float GIRO = 30;
    /** A cell nearer than this (sideways) says nothing about the way: a small step aside would turn the body around. */
    static final double LONGE = 0.9;
    static final double NO_MEIO = 0.15;

    /** Where it is turning to; NaN before the first look. */
    private double alvo = Double.NaN;

    /** The angle of the game for this direction: 0 is +z, 90 is -x. */
    public static double angulo(double dx, double dz) {
        return Math.toDegrees(Math.atan2(dz, dx)) - 90;
    }

    /** From a to b by the short side, as -180 to 180. */
    public static double dif(double a, double b) {
        double d = (b - a) % 360;
        return d > 180 ? d - 360 : d < -180 ? d + 360 : d;
    }

    public static float vira(float de, double para, float max) {
        return (float) (de + Math.max(-max, Math.min(max, dif(de, para))));
    }

    /** Another trip: the old direction means nothing. */
    public void esquece() {
        alvo = Double.NaN;
    }

    /** The new angle of a body at x, z looking at de. frente: the middles (x, z) of the next cells of the way, in order. */
    public float olha(float de, double x, double z, double[][] frente) {
        for (int i = 0; i < frente.length; i++) {
            double[] c = frente[i];
            double dx = c[0] - x, dz = c[1] - z;
            if (Math.hypot(dx, dz) < LONGE) continue;
            // Already past it, on the way to the one after it.
            if (i + 1 < frente.length && dx * (frente[i + 1][0] - c[0]) + dz * (frente[i + 1][1] - c[1]) < 0) continue;
            alvo = angulo(dx, dz);
            break;
        }
        return Double.isNaN(alvo) ? de : vira(de, alvo, GIRO);
    }

    /** Past the middle of the cell at nx, nz, coming from ax, az, and still on the line. */
    public static boolean passou(double x, double z, double ax, double az, double nx, double nz) {
        double dx = nx - ax, dz = nz - az, len = Math.hypot(dx, dz);
        if (len < 1e-6) return false;
        double alem = ((x - nx) * dx + (z - nz) * dz) / len, lado = ((x - nx) * dz - (z - nz) * dx) / len;
        return alem >= 0 && Math.abs(lado) < 0.45;
    }

    /**
     * Which way to press, 1 long, or 0, 0 to let go of the keys. From the cell it left (ax, az) to the one it goes to
     * (nx, nz). Past the middle of that one it never turns back for it: on to depois, the next cell, when that is
     * straight ahead and open, else only sideways, as long as it is within tol, where the step ends anyway.
     */
    public static double[] empurra(double x, double z, double ax, double az, double nx, double nz, double[] depois, double tol) {
        double dx = nx - ax, dz = nz - az, len = Math.hypot(dx, dz);
        double vx = nx - x, vz = nz - z, d = Math.hypot(vx, vz);
        if (len > 1e-6) {
            dx /= len;
            dz /= len;
            double falta = vx * dx + vz * dz;
            if (falta < 0 && depois != null) {
                vx = depois[0] - x;
                vz = depois[1] - z;
                d = Math.hypot(vx, vz);
            } else if (falta < 0 && d < tol * 0.9) {
                vx -= falta * dx;
                vz -= falta * dz;
                d = Math.hypot(vx, vz);
            }
        }
        return d < NO_MEIO ? new double[]{0, 0} : new double[]{vx / d, vz / d};
    }

    /** The two keys (left, forward) that push a body looking at this angle that way. */
    public static double[] teclas(double angulo, double dx, double dz) {
        double r = Math.toRadians(angulo), sin = Math.sin(r), cos = Math.cos(r);
        return new double[]{dx * cos + dz * sin, dz * cos - dx * sin};
    }
}
