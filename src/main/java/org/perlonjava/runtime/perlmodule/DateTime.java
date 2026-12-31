package org.perlonjava.runtime.perlmodule;

import org.perlonjava.runtime.runtimetypes.*;

/**
 * Java XS implementation for DateTime.
 *
 * This replaces the C XS code in DateTime.xs, providing:
 * - _rd2ymd: Convert Rata Die days to year/month/day
 * - _ymd2rd: Convert year/month/day to Rata Die days
 * - _time_as_seconds: Convert h/m/s to total seconds
 * - _seconds_as_components: Convert seconds to h/m/s
 * - _normalize_tai_seconds: Normalize TAI seconds
 * - _normalize_leap_seconds: Handle leap second boundaries
 * - _is_leap_year: Check if year is leap year
 * - _day_length: Get day length (handles leap seconds)
 * - _day_has_leap_second: Check if day has leap second
 * - _accumulated_leap_seconds: Get total leap seconds
 */
public class DateTime extends PerlModuleBase {

    /**
     * Version of the DateTime XS API this implementation is compatible with.
     * Used by XSLoader to warn if the Perl module expects a different version.
     */
    public static final String XS_VERSION = "1.70";

    private static final int SECONDS_PER_DAY = 86400;
    private static final long DAYS_PER_400_YEARS = 146097L;
    private static final long DAYS_PER_4_YEARS = 1461L;
    private static final long MARCH_1 = 306L;

    private static final long MAX_YEAR = Long.MAX_VALUE / 400L;
    private static final long MAX_MONTH = Long.MAX_VALUE / 16L;
    private static final long MAX_DAY = Long.MAX_VALUE / 32L;

    private static final int[] PREVIOUS_MONTH_DOY = {0, 31, 59, 90, 120, 151, 181, 212, 243, 273, 304, 334};
    private static final int[] PREVIOUS_MONTH_DOLY = {0, 31, 60, 91, 121, 152, 182, 213, 244, 274, 305, 335};
    
    // Leap seconds table (from DateTime's leap_seconds.h)
    // Each entry: [rd_day, accumulated_leap_seconds]
    // rd_day is the FIRST day with that many accumulated leap seconds
    // The day BEFORE each entry (rd_day - 1) has 86401 seconds (leap second day)
    private static final long[][] LEAP_SECONDS = {
        {720075, 1},    // 1972-07-01 (leap second on 1972-06-30)
        {720259, 2},    // 1973-01-01 (leap second on 1972-12-31)
        {720624, 3},    // 1974-01-01
        {720989, 4},    // 1975-01-01
        {721354, 5},    // 1976-01-01
        {721720, 6},    // 1977-01-01
        {722085, 7},    // 1978-01-01
        {722450, 8},    // 1979-01-01
        {722815, 9},    // 1980-01-01
        {723362, 10},   // 1981-07-01
        {723727, 11},   // 1982-07-01
        {724092, 12},   // 1983-07-01
        {724823, 13},   // 1985-07-01
        {725737, 14},   // 1988-01-01
        {726468, 15},   // 1990-01-01
        {726833, 16},   // 1991-01-01
        {727380, 17},   // 1992-07-01
        {727745, 18},   // 1993-07-01
        {728110, 19},   // 1994-07-01
        {728659, 20},   // 1996-01-01
        {729206, 21},   // 1997-07-01
        {729755, 22},   // 1999-01-01
        {732312, 23},   // 2006-01-01
        {733408, 24},   // 2009-01-01
        {734685, 25},   // 2012-07-01
        {735780, 26},   // 2015-07-01
        {736330, 27},   // 2017-01-01
    };

    public DateTime() {
        super("DateTime", false);
    }

    public static void initialize() {
        DateTime module = new DateTime();
        try {
            module.registerMethod("_rd2ymd", null);
            module.registerMethod("_ymd2rd", null);
            module.registerMethod("_time_as_seconds", null);
            module.registerMethod("_seconds_as_components", null);
            module.registerMethod("_normalize_tai_seconds", null);
            module.registerMethod("_normalize_leap_seconds", null);
            module.registerMethod("_is_leap_year", null);
            module.registerMethod("_day_length", null);
            module.registerMethod("_day_has_leap_second", null);
            module.registerMethod("_accumulated_leap_seconds", null);
        } catch (NoSuchMethodException e) {
            System.err.println("Warning: Missing DateTime method: " + e.getMessage());
        }
    }

    private static boolean isLeapYear(long y) {
        return (y % 4 == 0) && ((y % 100 != 0) || (y % 400 == 0));
    }

    /**
     * _is_leap_year(self, year)
     */
    public static RuntimeList _is_leap_year(RuntimeArray args, int ctx) {
        long year = args.get(1).getLong();
        return new RuntimeScalar(isLeapYear(year) ? 1 : 0).getList();
    }

    /**
     * _rd2ymd(self, rd_days, extra)
     * Convert Rata Die days to year/month/day using 400-year cycle integer arithmetic
     * across the full signed 64-bit range.
     * If extra is true, also returns day_of_week, day_of_year, quarter, day_of_quarter.
     */
    public static RuntimeList _rd2ymd(RuntimeArray args, int ctx) {
        long rdDays = args.get(1).getLong();
        int extra = args.size() > 2 ? args.get(2).getInt() : 0;

        long d = rdDays;
        long yadj = d / DAYS_PER_400_YEARS;
        d = d % DAYS_PER_400_YEARS;
        if (d < 0) {
            yadj--;
            d += DAYS_PER_400_YEARS;
        }

        d += MARCH_1;

        long c = ((d * 4) - 1) / DAYS_PER_400_YEARS;
        d -= c * DAYS_PER_400_YEARS / 4;
        long y = ((d * 4) - 1) / DAYS_PER_4_YEARS;
        d -= y * DAYS_PER_4_YEARS / 4;
        long m = ((d * 12) + 1093) / 367L;
        d -= ((m * 367) - 1094) / 12;
        y += (c * 100) + (yadj * 400);

        if (m > 12) {
            ++y;
            m -= 12;
        }

        int month = (int) m;
        int day = (int) d;

        RuntimeList result = new RuntimeList();
        result.add(new RuntimeScalar(y));
        result.add(new RuntimeScalar(month));
        result.add(new RuntimeScalar(day));

        if (extra != 0) {
            long dow = rdDays % 7;
            if (dow <= 0) {
                dow += 7;
            }
            int quarter = (int) (((1.0 / 3.1) * month) + 1);
            int[] prevMonth = isLeapYear(y) ? PREVIOUS_MONTH_DOLY : PREVIOUS_MONTH_DOY;
            int doy = prevMonth[month - 1] + day;
            int doq = doy - prevMonth[(3 * quarter) - 3];

            result.add(new RuntimeScalar(dow));
            result.add(new RuntimeScalar(doy));
            result.add(new RuntimeScalar(quarter));
            result.add(new RuntimeScalar(doq));
        }

        return result;
    }

    private static long dtIvInRange(RuntimeScalar sv, long max, String name) {
        if (sv.type == RuntimeScalarType.TIED_SCALAR) {
            sv = sv.tiedFetch();
        }
        if (sv.getDefinedBoolean()) {
            double dv = sv.getDouble();
            if (!(dv >= -(double) max && dv <= (double) max)) {
                throw new PerlCompilerException(name + " " + sv.toString() + " is out of the range that DateTime supports (" + (-max) + " to " + max + ")");
            }
        }
        long iv = sv.getLong();
        if (iv > max || iv < -max) {
            throw new PerlCompilerException(name + " " + sv.toString() + " is out of the range that DateTime supports (" + (-max) + " to " + max + ")");
        }
        return iv;
    }

    /**
     * _ymd2rd(self, year, month, day)
     * Convert year/month/day to Rata Die days using 400-year cycle integer arithmetic
     * with range validation matching DateTime.xs.
     */
    public static RuntimeList _ymd2rd(RuntimeArray args, int ctx) {
        long y = dtIvInRange(args.get(1), MAX_YEAR, "Year");
        long m = dtIvInRange(args.get(2), MAX_MONTH, "Month");
        long d = dtIvInRange(args.get(3), MAX_DAY, "Day");

        long adj;
        if (m <= 2) {
            adj = (14 - m) / 12;
            y -= adj;
            m += 12 * adj;
        } else if (m > 14) {
            adj = (m - 3) / 12;
            y += adj;
            m -= 12 * adj;
        }

        if (y > MAX_YEAR + 1 || y < -MAX_YEAR - 1) {
            throw new PerlCompilerException("Year " + y + " is out of the range that DateTime supports (" + (-MAX_YEAR) + " to " + MAX_YEAR + ")");
        }

        if (y < 0) {
            adj = (399 - y) / 400;
            d -= DAYS_PER_400_YEARS * adj;
            y += 400 * adj;
        }

        d += (m * 367 - 1094) / 12
                + y % 100 * DAYS_PER_4_YEARS / 4
                + (y / 100 * 36524 + y / 400) - MARCH_1;

        return new RuntimeScalar(d).getList();
    }

    /**
     * _time_as_seconds(self, hour, minute, second)
     * Convert time components to total seconds.
     */
    public static RuntimeList _time_as_seconds(RuntimeArray args, int ctx) {
        long h = args.get(1).getLong();
        long m = args.get(2).getLong();
        long s = args.get(3).getLong();
        return new RuntimeScalar(h * 3600 + m * 60 + s).getList();
    }

    /**
     * _seconds_as_components(self, secs, utc_secs, secs_modifier)
     * Convert total seconds to hour/minute/second components.
     * Handles leap seconds when utc_secs >= 86400.
     */
    public static RuntimeList _seconds_as_components(RuntimeArray args, int ctx) {
        long secs = args.get(1).getLong();
        long utcSecs = args.size() > 2 ? args.get(2).getLong() : 0;
        long secsModifier = args.size() > 3 ? args.get(3).getLong() : 0;
        
        secs -= secsModifier;
        
        long h = secs / 3600;
        secs -= h * 3600;
        long m = secs / 60;
        long s = secs - (m * 60);
        
        // Handle leap second (utc_secs >= 86400)
        if (utcSecs >= SECONDS_PER_DAY) {
            if (utcSecs >= SECONDS_PER_DAY + 2) {
                throw new RuntimeException("Invalid UTC RD seconds value: " + utcSecs);
            }
            s += (utcSecs - SECONDS_PER_DAY) + 60;
            m = 59;
            h--;
            if (h < 0) {
                h = 23;
            }
        }
        
        RuntimeList result = new RuntimeList();
        result.add(new RuntimeScalar(h));
        result.add(new RuntimeScalar(m));
        result.add(new RuntimeScalar(s));
        return result;
    }

    /**
     * _normalize_tai_seconds(self, days, secs)
     * Normalizes seconds to be within 0..86399, adjusting days accordingly.
     * Modifies the scalar values in place (they are passed by reference).
     */
    public static RuntimeList _normalize_tai_seconds(RuntimeArray args, int ctx) {
        RuntimeScalar daysScalar = args.get(1);
        RuntimeScalar secsScalar = args.get(2);

        double daysDouble = daysScalar.getDouble();
        double secsDouble = secsScalar.getDouble();

        // Check for infinity/NaN - don't normalize non-finite values
        if (!Double.isFinite(daysDouble) || !Double.isFinite(secsDouble)) {
            return new RuntimeList();
        }

        long d = daysScalar.getLong();
        long s = secsScalar.getLong();

        long adj = Math.floorDiv(s, SECONDS_PER_DAY);
        long rem = Math.floorMod(s, SECONDS_PER_DAY);

        if ((adj > 0 && d > Long.MAX_VALUE - adj)
                || (adj < 0 && d < Long.MIN_VALUE - adj)) {
            return new RuntimeList();
        }

        d += adj;
        s = rem;

        // Modify in place
        daysScalar.set(d);
        secsScalar.set(s);

        return new RuntimeList();
    }

    /**
     * Get accumulated leap seconds for a given RD day.
     */
    private static long getAccumulatedLeapSeconds(long rdDay) {
        long leapSecs = 0;
        for (long[] entry : LEAP_SECONDS) {
            if (rdDay >= entry[0]) {
                leapSecs = entry[1];
            } else {
                break;
            }
        }
        return leapSecs;
    }

    /**
     * Get day length (86400 or 86401 for leap second days).
     * A day has 86401 seconds if a leap second is inserted at the end.
     */
    private static long getDayLength(long rdDay) {
        for (long[] entry : LEAP_SECONDS) {
            if (entry[0] == rdDay + 1) {
                // Day before a leap second insertion has 86401 seconds
                return 86401;
            }
        }
        return 86400;
    }

    /**
     * _normalize_leap_seconds(self, days, secs)
     * Normalizes seconds accounting for leap seconds.
     * Modifies the scalar values in place.
     */
    public static RuntimeList _normalize_leap_seconds(RuntimeArray args, int ctx) {
        RuntimeScalar daysScalar = args.get(1);
        RuntimeScalar secsScalar = args.get(2);

        double daysDouble = daysScalar.getDouble();
        double secsDouble = secsScalar.getDouble();

        // Check for infinity/NaN
        if (!Double.isFinite(daysDouble) || !Double.isFinite(secsDouble)) {
            return new RuntimeList();
        }

        long d = daysScalar.getLong();
        long s = secsScalar.getLong();

        long deltaDays = Math.floorDiv(s, SECONDS_PER_DAY);
        long rem = Math.floorMod(s, SECONDS_PER_DAY);

        if ((deltaDays > 0 && d > Long.MAX_VALUE - deltaDays - 1)
                || (deltaDays < 0 && d < Long.MIN_VALUE - deltaDays + 1)) {
            return new RuntimeList();
        }

        long newD = d + deltaDays;
        long leapsBefore = getAccumulatedLeapSeconds(d);
        long leapsAfter = getAccumulatedLeapSeconds(newD);

        s = rem - (leapsAfter - leapsBefore);
        d = newD;

        long dayLength = getDayLength(d);
        if (s >= dayLength) {
            s -= dayLength;
            d++;
        } else if (s < 0) {
            dayLength = getDayLength(d - 1);
            s += dayLength;
            d--;
        }

        daysScalar.set(d);
        secsScalar.set(s);

        return new RuntimeList();
    }

    /**
     * _day_length(self, utc_rd)
     * Returns the length of the given day (86400 or 86401 for leap second days).
     */
    public static RuntimeList _day_length(RuntimeArray args, int ctx) {
        long utcRd = args.get(1).getLong();
        return new RuntimeScalar(getDayLength(utcRd)).getList();
    }

    /**
     * _day_has_leap_second(self, utc_rd)
     * Returns 1 if the day has a leap second, 0 otherwise.
     */
    public static RuntimeList _day_has_leap_second(RuntimeArray args, int ctx) {
        long utcRd = args.get(1).getLong();
        return new RuntimeScalar(getDayLength(utcRd) > 86400 ? 1 : 0).getList();
    }

    /**
     * _accumulated_leap_seconds(self, utc_rd)
     * Returns the total accumulated leap seconds as of the given day.
     */
    public static RuntimeList _accumulated_leap_seconds(RuntimeArray args, int ctx) {
        long utcRd = args.get(1).getLong();
        return new RuntimeScalar(getAccumulatedLeapSeconds(utcRd)).getList();
    }
}
