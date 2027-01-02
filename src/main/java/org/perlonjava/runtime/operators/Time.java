package org.perlonjava.runtime.operators;

import org.perlonjava.runtime.runtimetypes.*;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.math.BigInteger;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.TextStyle;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import static org.perlonjava.runtime.runtimetypes.ErrorMessageUtil.stringifyException;
import static org.perlonjava.runtime.runtimetypes.GlobalVariable.getGlobalHash;
import static org.perlonjava.runtime.runtimetypes.GlobalVariable.getGlobalVariable;
import static org.perlonjava.runtime.runtimetypes.RuntimeScalarCache.getScalarInt;

/**
 * The Time class provides utility methods for retrieving and formatting time-related information.
 */
public class Time {

    // Static scheduler for alarm functionality - using daemon threads to allow JVM exit
    private static final ScheduledExecutorService alarmScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "PerlAlarmTimer");
        t.setDaemon(true);  // Daemon thread won't prevent JVM shutdown
        return t;
    });
    public static final class State {
        ScheduledFuture<?> currentAlarmTask;
        long alarmStartTime;
        int alarmDuration;
        Thread alarmTargetThread;
    }

    private static State state() {
        return PerlRuntime.current().timeState;
    }

    /**
     * Returns the current time in seconds since the Unix epoch with second precision.
     *
     * @return a RuntimeScalar representing the current time in seconds.
     */
    public static RuntimeScalar time() {
        return new RuntimeScalar(System.currentTimeMillis() / 1000L);
    }

    /**
     * Returns CPU time statistics for the current thread.
     * In list context, returns (user, system, cuser, csys) times in seconds.
     * In scalar context, returns only the user CPU time in seconds.
     *
     * @param ctx the context (RuntimeContextType.SCALAR or RuntimeContextType.LIST)
     * @return a RuntimeList containing CPU time values
     */
    public static RuntimeList times(int ctx) {
        ThreadMXBean bean = ManagementFactory.getThreadMXBean();
        long cpu = bean.isCurrentThreadCpuTimeSupported() ?
                bean.getCurrentThreadCpuTime() : 0L;
        long user = bean.isCurrentThreadCpuTimeSupported() ?
                bean.getCurrentThreadUserTime() : 0L;
        long system = cpu - user;

        double userTime = user / 1.0E9;  // user CPU time in seconds
        double systemTime = system / 1.0E9;  // system CPU time in seconds

        RuntimeList res = new RuntimeList();
        if (ctx == RuntimeContextType.SCALAR) {
            // In scalar context, return just the user CPU time
            res.add(userTime);
        } else {
            // In list context, return all four values
            res.add(userTime);  // user CPU time
            res.add(systemTime);  // system CPU time
            res.add(0);  // child user CPU time (not available in Java)
            res.add(0);  // child system CPU time (not available in Java)
        }
        return res;
    }

    /**
     * Converts a given epoch time to local time and returns a formatted list of time components.
     *
     * @param args a RuntimeList containing the epoch time as the first element.
     * @param ctx  the context type, which determines the format of the result.
     * @return a RuntimeList containing formatted local time components.
     */
    public static RuntimeList localtime(RuntimeList args, int ctx) {
        ZoneId localZone = localZoneId();
        ZonedDateTime date;
        if (args.isEmpty()) {
            date = ZonedDateTime.now(localZone);
        } else {
            RuntimeScalar value = args.getFirst().scalar();
            RuntimeScalar numValue = value.getNumber("localtime");
            double dval = numValue.getDouble();
            if (Double.isNaN(dval) || Double.isInfinite(dval)) {
                return returnUndefOrEmptyList(ctx);
            }
            BigInteger exact = numValue.getSignedBigint();
            if (exact.compareTo(BigInteger.valueOf(Long.MIN_VALUE)) < 0
                    || exact.compareTo(BigInteger.valueOf(Long.MAX_VALUE)) > 0) {
                emitTimeOverflowWarnings("localtime", value.toString());
                return returnUndefOrEmptyList(ctx);
            }
            long arg = exact.longValue();
            try {
                date = Instant.ofEpochSecond(arg).atZone(localZone);
            } catch (DateTimeException e) {
                emitTimeOverflowWarnings("localtime", arg);
                return returnUndefOrEmptyList(ctx);
            }
        }
        return getTimeComponents(ctx, date);
    }

    /**
     * Converts a given epoch time to UTC time and returns a formatted list of time components.
     *
     * @param args a RuntimeList containing the epoch time as the first element.
     * @param ctx  the context type, which determines the format of the result.
     * @return a RuntimeList containing formatted UTC time components.
     */
    public static RuntimeList gmtime(RuntimeList args, int ctx) {
        if (args.isEmpty()) {
            return getTimeComponents(ctx, ZonedDateTime.now(ZoneOffset.UTC));
        }
        RuntimeScalar value = args.getFirst().scalar();
        RuntimeScalar numValue = value.getNumber("gmtime");
        double dval = numValue.getDouble();
        if (Double.isNaN(dval) || Double.isInfinite(dval)) {
            return returnUndefOrEmptyList(ctx);
        }
        BigInteger exact = numValue.getSignedBigint();
        if (exact.compareTo(BigInteger.valueOf(Long.MIN_VALUE)) < 0
                || exact.compareTo(BigInteger.valueOf(Long.MAX_VALUE)) > 0) {
            emitTimeOverflowWarnings("gmtime", value.toString());
            return returnUndefOrEmptyList(ctx);
        }
        long arg = exact.longValue();
        // Match Perl 5's TIME_UPPER_BOUND (2147483647-12-29 12:00:00 UTC).
        if (arg > 67_767_976_233_316_800L) {
            emitTimeOverflowWarnings("gmtime", arg);
            return returnUndefOrEmptyList(ctx);
        }

        long epochDay = Math.floorDiv(arg, 86400L);
        int secOfDay = (int) Math.floorMod(arg, 86400L);
        int hour = secOfDay / 3600;
        int minute = (secOfDay % 3600) / 60;
        int second = secOfDay % 60;

        // Proleptic Gregorian Rata Die (0001-01-01 = 1; 1970-01-01 = 719163).
        long rd = epochDay + 719163L;
        long yadj = rd / 146097L;
        long d = rd % 146097L;
        if (d < 0) {
            yadj--;
            d += 146097L;
        }
        d += 306L;
        long c = ((d * 4) - 1) / 146097L;
        d -= c * 146097L / 4;
        long y = ((d * 4) - 1) / 1461L;
        d -= y * 1461L / 4;
        long m = ((d * 12) + 1093) / 367L;
        d -= ((m * 367) - 1094) / 12;
        y += (c * 100) + (yadj * 400);
        if (m > 12) {
            y++;
            m -= 12;
        }

        long tmYear = y - 1900L;
        if (tmYear < Integer.MIN_VALUE || tmYear > Integer.MAX_VALUE) {
            emitTimeOverflowWarnings("gmtime", arg);
            return returnUndefOrEmptyList(ctx);
        }

        int month = (int) m;
        int day = (int) d;
        // Rata Die 1 (0001-01-01) was Monday (1). rd % 7 gives 0=Sun..6=Sat.
        int wday = (int) Math.floorMod(rd, 7L);
        boolean leap = (y % 4 == 0) && ((y % 100 != 0) || (y % 400 == 0));
        int[] prevMonthDays = leap ? GM_PREV_MONTH_DOLY : GM_PREV_MONTH_DOY;
        int yday = prevMonthDays[month - 1] + day - 1;

        RuntimeList res = new RuntimeList();
        if (ctx == RuntimeContextType.SCALAR) {
            String dowStr = GM_DOW_SHORT[wday];
            String monStr = GM_MON_SHORT[month - 1];
            String dayStr = day < 10 ? " " + day : String.valueOf(day);
            res.add(String.format("%s %s %s %02d:%02d:%02d %d", dowStr, monStr, dayStr, hour, minute, second, y));
            return res;
        }
        res.add(second);
        res.add(minute);
        res.add(hour);
        res.add(day);
        res.add(month - 1);
        res.add((int) tmYear);
        res.add(wday);
        res.add(yday);
        res.add(0);
        return res;
    }

    private static final String[] GM_DOW_SHORT = {"Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat"};
    private static final String[] GM_MON_SHORT = {"Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"};
    private static final int[] GM_PREV_MONTH_DOY = {0, 31, 59, 90, 120, 151, 181, 212, 243, 273, 304, 334};
    private static final int[] GM_PREV_MONTH_DOLY = {0, 31, 60, 91, 121, 152, 182, 213, 244, 274, 305, 335};

    public static ZoneId localZoneId() {
        RuntimeScalar tzScalar = getGlobalHash("main::ENV").elements.get("TZ");
        String tz = tzScalar != null && tzScalar.getDefinedBoolean()
                ? tzScalar.toString()
                : System.getenv("TZ");
        if (tz == null || tz.isEmpty()) {
            return ZoneId.systemDefault();
        }

        ZoneOffset posixOffset = parsePosixTzOffset(tz);
        if (posixOffset != null) {
            return posixOffset;
        }

        try {
            return ZoneId.of(tz);
        } catch (DateTimeException ignored) {
            // POSIX forms such as CET-1CEST include an offset and daylight
            // abbreviation. Java's short zone ID retains the corresponding
            // regional DST rules even though it does not accept the full form.
            int nameEnd = 0;
            while (nameEnd < tz.length() && Character.isLetter(tz.charAt(nameEnd))) {
                nameEnd++;
            }
            if (nameEnd >= 3) {
                try {
                    return ZoneId.of(tz.substring(0, nameEnd));
                } catch (DateTimeException ignoredShortName) {
                    // Fall through to the host default for an unknown POSIX name.
                }
            }
            return ZoneId.systemDefault();
        }
    }

    private static ZoneOffset parsePosixTzOffset(String tz) {
        String s = tz.trim();
        if (s.equals("UTC") || s.equals("GMT")) {
            return ZoneOffset.UTC;
        }
        if (!(s.startsWith("UTC") || s.startsWith("GMT")) || s.length() < 5) {
            return null;
        }

        char sign = s.charAt(3);
        if (sign != '+' && sign != '-') {
            return null;
        }
        int pos = 4;
        int hourStart = pos;
        while (pos < s.length() && Character.isDigit(s.charAt(pos))) {
            pos++;
        }
        if (pos == hourStart) {
            return null;
        }

        int hours;
        int minutes = 0;
        try {
            hours = Integer.parseInt(s.substring(hourStart, pos));
            if (pos < s.length()) {
                if (s.charAt(pos) == ':') {
                    pos++;
                }
                int minuteStart = pos;
                while (pos < s.length() && Character.isDigit(s.charAt(pos)) && pos - minuteStart < 2) {
                    pos++;
                }
                if (pos > minuteStart) {
                    minutes = Integer.parseInt(s.substring(minuteStart, pos));
                }
            }
        } catch (NumberFormatException e) {
            return null;
        }

        if (hours > 18 || minutes > 59) {
            return null;
        }

        int totalSeconds = hours * 3600 + minutes * 60;
        // POSIX TZ signs are inverted: UTC+9 means local time is UTC-09:00.
        if (sign == '+') {
            totalSeconds = -totalSeconds;
        }
        return ZoneOffset.ofTotalSeconds(totalSeconds);
    }

    // Perl's scalar gmtime/localtime returns ctime(3) format: "Sun Jan  1 00:00:00 1970"
    // Do NOT use DateTimeFormatter.RFC_1123_DATE_TIME — it produces "Sun, 1 Jan 1970 00:00:00 GMT"
    // which has wrong field order/format, and crashes with DateTimeException for years > 4 digits.
    private static String formatCtime(ZonedDateTime date) {
        String dow = date.getDayOfWeek().getDisplayName(TextStyle.SHORT, Locale.ENGLISH);
        String mon = date.getMonth().getDisplayName(TextStyle.SHORT, Locale.ENGLISH);
        int day = date.getDayOfMonth();
        String dayStr = day < 10 ? " " + day : String.valueOf(day);
        int h = date.getHour(), m = date.getMinute(), s = date.getSecond();
        int year = date.getYear();
        return String.format("%s %s %s %02d:%02d:%02d %d", dow, mon, dayStr, h, m, s, year);
    }

    private static void emitTimeOverflowWarnings(String funcName, long arg) {
        emitTimeOverflowWarnings(funcName, Long.toString(arg));
    }

    private static void emitTimeOverflowWarnings(String funcName, String arg) {
        boolean positive = !arg.startsWith("-");
        String direction = positive ? "too large" : "too small";
        WarnDie.warnWithCategory(
                new RuntimeScalar(funcName + "(" + arg + ") " + direction),
                RuntimeScalarCache.scalarEmptyString,
                "overflow"
        );
        WarnDie.warnWithCategory(
                new RuntimeScalar(funcName + "(" + arg + ") failed"),
                RuntimeScalarCache.scalarEmptyString,
                "overflow"
        );
    }

    private static RuntimeList returnUndefOrEmptyList(int ctx) {
        RuntimeList res = new RuntimeList();
        if (ctx == RuntimeContextType.SCALAR) {
            res.add(new RuntimeScalar()); // undef
        }
        return res;
    }

    private static RuntimeList getTimeComponents(int ctx, ZonedDateTime date) {
        RuntimeList res = new RuntimeList();
        if (ctx == RuntimeContextType.SCALAR) {
            res.add(formatCtime(date));
            return res;
        }
        //      0    1    2     3     4    5     6     7     8
        //   ($sec,$min,$hour,$mday,$mon,$year,$wday,$yday,$isdst)
        res.add(date.getSecond());
        res.add(date.getMinute());
        res.add(date.getHour());
        res.add(date.getDayOfMonth());
        res.add(date.getMonth().getValue() - 1);
        res.add(date.getYear() - 1900);
        // Java DayOfWeek: 1=Mon..7=Sun; Perl wday: 0=Sun..6=Sat. The % 7 maps 7(Sun)->0, 1(Mon)->1, etc.
        res.add(date.getDayOfWeek().getValue() % 7);
        res.add(date.getDayOfYear() - 1);
        res.add(date.getZone().getRules().isDaylightSavings(date.toInstant()) ? 1 : 0);
        return res;
    }

    public static RuntimeScalar sleep(RuntimeScalar runtimeScalar) {
        return sleepInternal(runtimeScalar, false);
    }

    public static RuntimeScalar sleepPrecise(RuntimeScalar runtimeScalar) {
        return sleepInternal(runtimeScalar, true);
    }

    public static RuntimeScalar sleepNanoseconds(long delay) {
        RuntimeIO.flushAllHandles();
        if (delay == 0) {
            return getScalarInt(0);
        }
        long startTime = System.nanoTime();
        try {
            TimeUnit.NANOSECONDS.sleep(delay);
        } catch (InterruptedException e) {
            long elapsed = System.nanoTime() - startTime;
            handleInterruptedSleep();
            return new RuntimeScalar(elapsed);
        }
        return new RuntimeScalar(System.nanoTime() - startTime);
    }

    private static RuntimeScalar sleepInternal(RuntimeScalar runtimeScalar, boolean preciseReturn) {
        RuntimeIO.flushAllHandles();

        long s = (long) (runtimeScalar.getDouble() * 1000);

        if (s < 0) {
            getGlobalVariable("main::!").set("Invalid argument");
            WarnDie.warn(
                    new RuntimeScalar(stringifyException(
                            new PerlCompilerException("sleep() with negative argument")
                    )),
                    new RuntimeScalar());
            return getScalarInt(0);
        }

        // Round the delay up to a whole nanosecond so a fractional-millisecond
        // request such as 0.0105 never returns before its deadline.
        long delayNanos = (long) Math.ceil(runtimeScalar.getDouble() * 1_000_000_000.0);
        long startTime = System.nanoTime();
        try {
            TimeUnit.NANOSECONDS.sleep(delayNanos);
        } catch (InterruptedException e) {
            handleInterruptedSleep();
        }
        long endTime = System.nanoTime();
        long actualSleepTime = endTime - startTime;
        double sleptSeconds = actualSleepTime / 1_000_000_000.0;
        return new RuntimeScalar(preciseReturn ? sleptSeconds : Math.floor(sleptSeconds));
    }

    private static void handleInterruptedSleep() {
        // A queued signal handler may itself change $!. Report the interrupted
        // sleep errno after dispatching that handler.
        PerlSignalQueue.checkPendingSignals();
        getGlobalVariable("main::!").set(ErrnoVariable.EAGAIN());
    }

    /**
     * Sets an alarm to go off after the specified number of seconds.
     * Returns the number of seconds remaining from a previous alarm, if any.
     *
     * @param ctx  the runtime context
     * @param args the arguments (seconds to wait)
     * @return a RuntimeScalar representing the seconds remaining from previous alarm
     */
    public static RuntimeScalar alarm(int ctx, RuntimeBase... args) {
        State state = state();
        int seconds = 0;
        if (args.length > 0) {
            seconds = args[0].scalar().getInt();
        }

        // Calculate remaining time on previous timer
        int remainingTime = 0;
        if (state.currentAlarmTask != null && !state.currentAlarmTask.isDone()) {
            long elapsedTime = (System.currentTimeMillis() - state.alarmStartTime) / 1000;
            remainingTime = Math.max(0, state.alarmDuration - (int) elapsedTime);
            state.currentAlarmTask.cancel(false);
        }

        if (seconds == 0) {
            state.currentAlarmTask = null;
            return new RuntimeScalar(remainingTime);
        }

        // Set up new alarm
        state.alarmStartTime = System.currentTimeMillis();
        state.alarmDuration = seconds;
        state.alarmTargetThread = Thread.currentThread();
        PerlRuntime alarmOwner = PerlRuntime.current();
        Thread targetThread = state.alarmTargetThread;

        state.currentAlarmTask = alarmScheduler.schedule(
                () -> dispatchAlarm(alarmOwner, targetThread), seconds, TimeUnit.SECONDS);

        return new RuntimeScalar(remainingTime);
    }

    static void dispatchAlarm(PerlRuntime owner, Thread targetThread) {
        try (PerlRuntime.Binding ignored = owner.bind()) {
            RuntimeScalar sig = getGlobalHash("main::SIG").get("ALRM");
            if (sig.getDefinedBoolean()) {
                // Queue the signal for processing in the target thread
                PerlSignalQueue.enqueue("ALRM", sig);
                // Interrupt the target thread to break out of blocking operations
                targetThread.interrupt();
            }
        }
    }

    /**
     * Check and process any pending signals.
     * This method should be called at safe execution points in the interpreter.
     */
    public static void checkPendingSignals() {
        PerlSignalQueue.processSignals();
    }

    /**
     * Check if an alarm is currently active.
     * Used by regex engine to decide whether to use timeout wrapper.
     *
     * @return true if alarm is active, false otherwise
     */
    public static boolean hasActiveAlarm() {
        State state = state();
        return state.currentAlarmTask != null && !state.currentAlarmTask.isDone();
    }

    /**
     * Get the remaining time in seconds until the alarm fires.
     *
     * @return seconds remaining, or 0 if no alarm active
     */
    public static int getAlarmRemainingSeconds() {
        State state = state();
        if (!hasActiveAlarm()) {
            return 0;
        }
        long elapsedTime = (System.currentTimeMillis() - state.alarmStartTime) / 1000;
        return Math.max(0, state.alarmDuration - (int) elapsedTime);
    }

    public static void cancelCurrentAlarm() {
        State state = state();
        if (state.currentAlarmTask != null) {
            state.currentAlarmTask.cancel(false);
            state.currentAlarmTask = null;
        }
    }

    /**
     * Shuts down the alarm scheduler to allow clean JVM exit.
     * This method is called by the shutdown hook and can also be called manually.
     */
    public static void shutdownAlarmScheduler() {
        PerlRuntime runtime = PerlRuntime.currentOrNull();
        if (runtime != null && runtime.timeState.currentAlarmTask != null
                && !runtime.timeState.currentAlarmTask.isDone()) {
            runtime.timeState.currentAlarmTask.cancel(false);
            runtime.timeState.currentAlarmTask = null;
        }

        if (!alarmScheduler.isShutdown()) {
            alarmScheduler.shutdown();
            try {
                // Wait a reasonable time for existing tasks to terminate
                if (!alarmScheduler.awaitTermination(1, TimeUnit.SECONDS)) {
                    alarmScheduler.shutdownNow();
                }
            } catch (InterruptedException e) {
                // Re-cancel if current thread also interrupted
                alarmScheduler.shutdownNow();
                // Preserve interrupt status
                Thread.currentThread().interrupt();
            }
        }
    }
}
