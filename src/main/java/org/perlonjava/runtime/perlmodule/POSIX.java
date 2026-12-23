package org.perlonjava.runtime.perlmodule;

import org.perlonjava.runtime.io.DupIOHandle;
import org.perlonjava.runtime.io.IOHandle;
import org.perlonjava.runtime.nativ.NativeUtils;
import org.perlonjava.runtime.nativ.ffm.FFMPosix;
import org.perlonjava.runtime.nativ.ffm.FFMPosixInterface;
import org.perlonjava.runtime.operators.IOOperator;
import org.perlonjava.runtime.operators.Time;
import org.perlonjava.runtime.runtimetypes.*;

import java.time.*;
import java.time.format.DateTimeFormatter;
import java.time.format.TextStyle;
import java.time.temporal.WeekFields;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class POSIX extends PerlModuleBase {

    private static final Pattern FORMAT_PATTERN = Pattern.compile("%([EO])?([%aAbBcCdDeFgGhHIjmMnpPrRsStTuUVwWxXyYzZ])");

    public POSIX() {
        super("POSIX", false);
    }

    public static void initialize() {
        POSIX module = new POSIX();
        try {
            module.registerMethod("_strftime", "strftime", null);
            module.registerMethod("tzset", null);
            module.registerMethod("_mktime", "mktime", null);
            module.registerMethod("_time", "posix_time", null);
            module.registerMethod("_sleep", "posix_sleep", null);
            module.registerMethod("_alarm", "posix_alarm", null);
            module.registerMethod("_getpid", "getpid", null);
            module.registerMethod("_getppid", "getppid", null);
            module.registerMethod("_getuid", "getuid", null);
            module.registerMethod("_geteuid", "geteuid", null);
            module.registerMethod("_getgid", "getgid", null);
            module.registerMethod("_getegid", "getegid", null);
            module.registerMethod("_getgroups", "getgroups", null);
            module.registerMethod("_getlogin", "getlogin", null);
            module.registerMethod("_setuid", "setuid", null);
            module.registerMethod("_setgid", "setgid", null);
            module.registerMethod("_pathconf", "pathconf", null);
            module.registerMethod("_getcwd", "getcwd", null);
            module.registerMethod("_strerror", "strerror", null);
            module.registerMethod("_access", "access", null);
            module.registerMethod("_mkfifo", "posix_mkfifo", null);
            module.registerMethod("_dup2", "dup2", null);
            
            // Low-level FD operations
            module.registerMethod("_pipe", "posix_pipe", null);
            module.registerMethod("_dup", "posix_dup", null);
            module.registerMethod("_open", "posix_open", null);
            module.registerMethod("_close", "posix_close", null);
            module.registerMethod("_read", "posix_read", null);
            module.registerMethod("_write", "posix_write", null);
            module.registerMethod("_lseek", "posix_lseek", null);
            module.registerMethod("_fcntl", "posix_fcntl", null);
            module.registerMethod("_isatty", "posix_isatty", null);
            module.registerMethod("_setsid", "posix_setsid", null);
            module.registerMethod("_ttyname", "posix_ttyname", null);
            module.registerMethod("_setlocale", "setlocale", null);

            // POSIX::Termios methods (registered in POSIX::Termios namespace)
            module.registerMethod("POSIX::Termios::_new", "termios_new", null);
            module.registerMethod("POSIX::Termios::_getattr", "termios_getattr", null);
            module.registerMethod("POSIX::Termios::_setattr", "termios_setattr", null);
            module.registerMethod("POSIX::Termios::_getiflag", "termios_getiflag", null);
            module.registerMethod("POSIX::Termios::_getoflag", "termios_getoflag", null);
            module.registerMethod("POSIX::Termios::_getcflag", "termios_getcflag", null);
            module.registerMethod("POSIX::Termios::_getlflag", "termios_getlflag", null);
            module.registerMethod("POSIX::Termios::_getcc", "termios_getcc", null);
            module.registerMethod("POSIX::Termios::_setiflag", "termios_setiflag", null);
            module.registerMethod("POSIX::Termios::_setoflag", "termios_setoflag", null);
            module.registerMethod("POSIX::Termios::_setcflag", "termios_setcflag", null);
            module.registerMethod("POSIX::Termios::_setlflag", "termios_setlflag", null);
            module.registerMethod("POSIX::Termios::_setcc", "termios_setcc", null);
            module.registerMethod("POSIX::Termios::_getispeed", "termios_getispeed", null);
            module.registerMethod("POSIX::Termios::_getospeed", "termios_getospeed", null);
            module.registerMethod("POSIX::Termios::_setispeed", "termios_setispeed", null);
            module.registerMethod("POSIX::Termios::_setospeed", "termios_setospeed", null);

            // Termios constants
            module.registerMethod("_const_TCSANOW", "const_TCSANOW", null);
            module.registerMethod("_const_TCSADRAIN", "const_TCSADRAIN", null);
            module.registerMethod("_const_TCSAFLUSH", "const_TCSAFLUSH", null);
            module.registerMethod("_const_ECHO", "const_ECHO", null);
            module.registerMethod("_const_ECHOE", "const_ECHOE", null);
            module.registerMethod("_const_ECHOK", "const_ECHOK", null);
            module.registerMethod("_const_ECHONL", "const_ECHONL", null);
            module.registerMethod("_const_ICANON", "const_ICANON", null);
            module.registerMethod("_const_IEXTEN", "const_IEXTEN", null);
            module.registerMethod("_const_ISIG", "const_ISIG", null);
            module.registerMethod("_const_BRKINT", "const_BRKINT", null);
            module.registerMethod("_const_ICRNL", "const_ICRNL", null);
            module.registerMethod("_const_INPCK", "const_INPCK", null);
            module.registerMethod("_const_ISTRIP", "const_ISTRIP", null);
            module.registerMethod("_const_IXON", "const_IXON", null);
            module.registerMethod("_const_OPOST", "const_OPOST", null);
            module.registerMethod("_const_CS8", "const_CS8", null);
            module.registerMethod("_const_CSIZE", "const_CSIZE", null);
            module.registerMethod("_const_PARENB", "const_PARENB", null);
            module.registerMethod("_const_VEOF", "const_VEOF", null);
            module.registerMethod("_const_VEOL", "const_VEOL", null);
            module.registerMethod("_const_VERASE", "const_VERASE", null);
            module.registerMethod("_const_VINTR", "const_VINTR", null);
            module.registerMethod("_const_VKILL", "const_VKILL", null);
            module.registerMethod("_const_VMIN", "const_VMIN", null);
            module.registerMethod("_const_VQUIT", "const_VQUIT", null);
            module.registerMethod("_const_VSTART", "const_VSTART", null);
            module.registerMethod("_const_VSTOP", "const_VSTOP", null);
            module.registerMethod("_const_VSUSP", "const_VSUSP", null);
            module.registerMethod("_const_VTIME", "const_VTIME", null);

            // Fcntl constants
            module.registerMethod("_const_F_DUPFD", "const_F_DUPFD", null);
            module.registerMethod("_const_F_GETFD", "const_F_GETFD", null);
            module.registerMethod("_const_F_SETFD", "const_F_SETFD", null);
            module.registerMethod("_const_F_GETFL", "const_F_GETFL", null);
            module.registerMethod("_const_F_SETFL", "const_F_SETFL", null);
            module.registerMethod("_const_FD_CLOEXEC", "const_FD_CLOEXEC", null);
            module.registerMethod("_const_O_NONBLOCK", "const_O_NONBLOCK", null);
            
            // Access constants
            module.registerMethod("_const_F_OK", "const_F_OK", null);
            module.registerMethod("_const_R_OK", "const_R_OK", null);
            module.registerMethod("_const_W_OK", "const_W_OK", null);
            module.registerMethod("_const_X_OK", "const_X_OK", null);
            
            // Seek constants
            module.registerMethod("_const_SEEK_SET", "const_SEEK_SET", null);
            module.registerMethod("_const_SEEK_CUR", "const_SEEK_CUR", null);
            module.registerMethod("_const_SEEK_END", "const_SEEK_END", null);
            module.registerMethod("_const_LONG_MAX", "const_LONG_MAX", null);

            // Signal constants
            module.registerMethod("_const_SIGHUP", "const_SIGHUP", null);
            module.registerMethod("_const_SIGINT", "const_SIGINT", null);
            module.registerMethod("_const_SIGQUIT", "const_SIGQUIT", null);
            module.registerMethod("_const_SIGILL", "const_SIGILL", null);
            module.registerMethod("_const_SIGTRAP", "const_SIGTRAP", null);
            module.registerMethod("_const_SIGABRT", "const_SIGABRT", null);
            module.registerMethod("_const_SIGBUS", "const_SIGBUS", null);
            module.registerMethod("_const_SIGFPE", "const_SIGFPE", null);
            module.registerMethod("_const_SIGKILL", "const_SIGKILL", null);
            module.registerMethod("_const_SIGUSR1", "const_SIGUSR1", null);
            module.registerMethod("_const_SIGSEGV", "const_SIGSEGV", null);
            module.registerMethod("_const_SIGUSR2", "const_SIGUSR2", null);
            module.registerMethod("_const_SIGPIPE", "const_SIGPIPE", null);
            module.registerMethod("_const_SIGALRM", "const_SIGALRM", null);
            module.registerMethod("_const_SIGTERM", "const_SIGTERM", null);
            module.registerMethod("_const_SIGCHLD", "const_SIGCHLD", null);
            module.registerMethod("_const_SIGCONT", "const_SIGCONT", null);
            module.registerMethod("_const_SIGSTOP", "const_SIGSTOP", null);
            module.registerMethod("_const_SIGTSTP", "const_SIGTSTP", null);

            // Errno constants
            module.registerMethod("_const_EPERM", "const_EPERM", null);
            module.registerMethod("_const_ENOENT", "const_ENOENT", null);
            module.registerMethod("_const_ESRCH", "const_ESRCH", null);
            module.registerMethod("_const_EINTR", "const_EINTR", null);
            module.registerMethod("_const_EIO", "const_EIO", null);
            module.registerMethod("_const_ENXIO", "const_ENXIO", null);
            module.registerMethod("_const_E2BIG", "const_E2BIG", null);
            module.registerMethod("_const_ENOEXEC", "const_ENOEXEC", null);
            module.registerMethod("_const_EBADF", "const_EBADF", null);
            module.registerMethod("_const_ECHILD", "const_ECHILD", null);
            module.registerMethod("_const_EAGAIN", "const_EAGAIN", null);
            module.registerMethod("_const_ENOMEM", "const_ENOMEM", null);
            module.registerMethod("_const_EACCES", "const_EACCES", null);
            module.registerMethod("_const_EFAULT", "const_EFAULT", null);
            module.registerMethod("_const_ENOTBLK", "const_ENOTBLK", null);
            module.registerMethod("_const_EBUSY", "const_EBUSY", null);
            module.registerMethod("_const_EEXIST", "const_EEXIST", null);
            module.registerMethod("_const_EXDEV", "const_EXDEV", null);
            module.registerMethod("_const_ENODEV", "const_ENODEV", null);
            module.registerMethod("_const_ENOTDIR", "const_ENOTDIR", null);
            module.registerMethod("_const_EISDIR", "const_EISDIR", null);
            module.registerMethod("_const_EINVAL", "const_EINVAL", null);
            module.registerMethod("_const_ENFILE", "const_ENFILE", null);
            module.registerMethod("_const_EMFILE", "const_EMFILE", null);
            module.registerMethod("_const_ENOTTY", "const_ENOTTY", null);
            module.registerMethod("_const_ETXTBSY", "const_ETXTBSY", null);
            module.registerMethod("_const_EFBIG", "const_EFBIG", null);
            module.registerMethod("_const_ENOSPC", "const_ENOSPC", null);
            module.registerMethod("_const_ESPIPE", "const_ESPIPE", null);
            module.registerMethod("_const_EROFS", "const_EROFS", null);
            module.registerMethod("_const_EMLINK", "const_EMLINK", null);
            module.registerMethod("_const_EPIPE", "const_EPIPE", null);
            module.registerMethod("_const_EDOM", "const_EDOM", null);
            module.registerMethod("_const_ERANGE", "const_ERANGE", null);
            module.registerMethod("_const_EWOULDBLOCK", "const_EWOULDBLOCK", null);
            module.registerMethod("_const_ECONNRESET", "const_ECONNRESET", null);
            module.registerMethod("_const_EINPROGRESS", "const_EINPROGRESS", null);

            // uname
            module.registerMethod("_uname", "uname", null);

            // sigprocmask (stub)
            module.registerMethod("_sigprocmask", "sigprocmask", null);

            // Wait status macros
            module.registerMethod("_WIFEXITED", "wifexited", null);
            module.registerMethod("_WEXITSTATUS", "wexitstatus", null);
            module.registerMethod("_WIFSIGNALED", "wifsignaled", null);
            module.registerMethod("_WTERMSIG", "wtermsig", null);
            module.registerMethod("_WIFSTOPPED", "wifstopped", null);
            module.registerMethod("_WSTOPSIG", "wstopsig", null);
            module.registerMethod("_WCOREDUMP", "wcoredump", null);

            // _exit / _do_exit
            module.registerMethod("_do_exit", "do_exit", null);
        } catch (NoSuchMethodException e) {
            System.err.println("Warning: Missing POSIX method: " + e.getMessage());
        }
    }

    /**
     * POSIX strftime - convert date and time to string.
     * Arguments: fmt, sec, min, hour, mday, mon, year, [wday, yday, isdst]
     */
    public static RuntimeList strftime(RuntimeArray args, int ctx) {
        if (args.size() < 7) {
            throw new IllegalArgumentException("strftime requires at least 7 arguments");
        }

        String format = args.get(0).toString();
        int sec = args.get(1).getInt();
        int min = args.get(2).getInt();
        int hour = args.get(3).getInt();
        int mday = args.get(4).getInt();
        int mon = args.get(5).getInt();      // 0-based
        int year = args.get(6).getInt();     // years since 1900

        // wday, yday, isdst are ignored as per POSIX spec - they're computed from other values
        int actualYear = year + 1900;
        int actualMon = mon + 1;  // Convert to 1-based for Java

        // Create LocalDateTime
        LocalDateTime dateTime;
        try {
            dateTime = LocalDateTime.of(actualYear, actualMon, mday, hour, min, sec);
        } catch (Exception e) {
            return new RuntimeScalar("").getList();
        }

        // Get timezone info for %z and %Z
        ZonedDateTime zonedDateTime = dateTime.atZone(Time.localZoneId());

        String result = formatStrftime(format, zonedDateTime);
        return new RuntimeScalar(result).getList();
    }

    /**
     * Refresh timezone state after a change to {@code $ENV{TZ}}.
     *
     * <p>PerlOnJava's time operators consult the Perl environment dynamically,
     * so there is no native process cache to invalidate. Providing the POSIX
     * entry point gives callers the standard synchronization boundary while
     * preserving localized {@code %ENV} behavior.</p>
     */
    public static RuntimeList tzset(RuntimeArray args, int ctx) {
        return RuntimeScalarCache.scalarUndef.getList();
    }

    /**
     * Format a ZonedDateTime using strftime format codes.
     */
    public static String formatStrftime(String format, ZonedDateTime dt) {
        StringBuffer result = new StringBuffer();
        Matcher m = FORMAT_PATTERN.matcher(format);

        while (m.find()) {
            String modifier = m.group(1);  // E or O modifier (ignored for now)
            String code = m.group(2);
            String replacement = formatCode(code, dt);
            m.appendReplacement(result, Matcher.quoteReplacement(replacement));
        }
        m.appendTail(result);

        return result.toString();
    }

    /**
     * Calculate POSIX-style week number where days before the first occurrence
     * of the specified day are week 0.
     * %U: Sunday as first day of week
     * %W: Monday as first day of week
     */
    private static int calculateWeekNumber(ZonedDateTime dt, DayOfWeek firstDayOfWeek) {
        int dayOfYear = dt.getDayOfYear();  // 1-based
        
        // Find the day of week of Jan 1
        LocalDate jan1 = LocalDate.of(dt.getYear(), 1, 1);
        DayOfWeek jan1Dow = jan1.getDayOfWeek();
        
        // Calculate day of year (1-based) of the first occurrence of firstDayOfWeek
        // Java DayOfWeek: MONDAY=1, TUESDAY=2, ... SUNDAY=7
        int jan1DowValue = jan1Dow.getValue();  // 1-7
        int firstDowValue = firstDayOfWeek.getValue();  // 1-7
        
        int daysUntilFirstWeekStart = (firstDowValue - jan1DowValue + 7) % 7;
        // If Jan 1 is the firstDayOfWeek, daysUntilFirstWeekStart is 0
        int firstWeekStartDoy = 1 + daysUntilFirstWeekStart;  // day of year when week 1 starts
        
        if (dayOfYear < firstWeekStartDoy) {
            return 0;  // Before the first occurrence of firstDayOfWeek
        }
        
        // Week 1 starts on firstWeekStartDoy
        return (dayOfYear - firstWeekStartDoy) / 7 + 1;
    }

    private static String formatCode(String code, ZonedDateTime dt) {
        Locale locale = Locale.getDefault();
        
        switch (code) {
            case "%": return "%";
            case "a": return dt.getDayOfWeek().getDisplayName(TextStyle.SHORT, locale);
            case "A": return dt.getDayOfWeek().getDisplayName(TextStyle.FULL, locale);
            case "b":
            case "h": return dt.getMonth().getDisplayName(TextStyle.SHORT, locale);
            case "B": return dt.getMonth().getDisplayName(TextStyle.FULL, locale);
            case "c": return dt.format(DateTimeFormatter.ofPattern("EEE MMM d HH:mm:ss yyyy", locale));
            case "C": return String.format("%02d", dt.getYear() / 100);
            case "d": return String.format("%02d", dt.getDayOfMonth());
            case "D": return dt.format(DateTimeFormatter.ofPattern("MM/dd/yy", locale));
            case "e": return String.format("%2d", dt.getDayOfMonth());
            case "F": return dt.format(DateTimeFormatter.ISO_LOCAL_DATE);
            case "g": {
                // ISO week-based year, last 2 digits
                int weekYear = dt.get(WeekFields.ISO.weekBasedYear());
                return String.format("%02d", weekYear % 100);
            }
            case "G": {
                // ISO week-based year, 4 digits
                return String.format("%04d", dt.get(WeekFields.ISO.weekBasedYear()));
            }
            case "H": return String.format("%02d", dt.getHour());
            case "I": {
                int hour12 = dt.getHour() % 12;
                return String.format("%02d", hour12 == 0 ? 12 : hour12);
            }
            case "j": return String.format("%03d", dt.getDayOfYear());
            case "m": return String.format("%02d", dt.getMonthValue());
            case "M": return String.format("%02d", dt.getMinute());
            case "n": return "\n";
            case "p": return dt.getHour() < 12 ? "AM" : "PM";
            case "P": return dt.getHour() < 12 ? "am" : "pm";
            case "r": {
                int hour12 = dt.getHour() % 12;
                hour12 = hour12 == 0 ? 12 : hour12;
                return String.format("%02d:%02d:%02d %s", hour12, dt.getMinute(), dt.getSecond(),
                        dt.getHour() < 12 ? "AM" : "PM");
            }
            case "R": return String.format("%02d:%02d", dt.getHour(), dt.getMinute());
            case "s": return String.valueOf(dt.toEpochSecond());
            case "S": return String.format("%02d", dt.getSecond());
            case "t": return "\t";
            case "T": return String.format("%02d:%02d:%02d", dt.getHour(), dt.getMinute(), dt.getSecond());
            case "u": {
                // Monday=1 .. Sunday=7
                int dow = dt.getDayOfWeek().getValue();
                return String.valueOf(dow);
            }
            case "U": {
                // Week number (Sunday as first day), 00-53
                // Days before first Sunday of year are week 0
                int weekNum = calculateWeekNumber(dt, DayOfWeek.SUNDAY);
                return String.format("%02d", weekNum);
            }
            case "V": {
                // ISO week number
                int weekNum = dt.get(WeekFields.ISO.weekOfWeekBasedYear());
                return String.format("%02d", weekNum);
            }
            case "w": {
                // Sunday=0 .. Saturday=6
                int dow = dt.getDayOfWeek().getValue() % 7;
                return String.valueOf(dow);
            }
            case "W": {
                // Week number (Monday as first day), 00-53
                // Days before first Monday of year are week 0
                int weekNum = calculateWeekNumber(dt, DayOfWeek.MONDAY);
                return String.format("%02d", weekNum);
            }
            case "x": return dt.format(DateTimeFormatter.ofPattern("MM/dd/yy", locale));
            case "X": return dt.format(DateTimeFormatter.ofPattern("HH:mm:ss", locale));
            case "y": return String.format("%02d", dt.getYear() % 100);
            case "Y": return String.format("%04d", dt.getYear());
            case "z": {
                ZoneOffset offset = dt.getOffset();
                int totalSeconds = offset.getTotalSeconds();
                int hours = totalSeconds / 3600;
                int minutes = Math.abs((totalSeconds % 3600) / 60);
                return String.format("%+03d%02d", hours, minutes);
            }
            case "Z": {
                if (dt.getZone().equals(ZoneOffset.UTC)) {
                    return "UTC";
                }
                return dt.format(DateTimeFormatter.ofPattern("z", Locale.ENGLISH));
            }
            default: return "%" + code;
        }
    }

    /**
     * POSIX mktime - convert time structure to epoch.
     * Arguments: sec, min, hour, mday, mon, year, [wday, yday, isdst]
     */
    public static RuntimeList mktime(RuntimeArray args, int ctx) {
        if (args.size() < 6) {
            return new RuntimeScalar(-1).getList();
        }

        int sec = args.get(0).getInt();
        int min = args.get(1).getInt();
        int hour = args.get(2).getInt();
        int mday = args.get(3).getInt();
        int mon = args.get(4).getInt();
        int year = args.get(5).getInt();

        int actualYear = year + 1900;
        int actualMon = mon + 1;

        try {
            // mktime normalizes out-of-range fields (Time::Simple deliberately
            // passes hour-1 during DST), so construct from midnight and add the
            // supplied hour instead of rejecting hour == -1.
            LocalDateTime ldt = LocalDateTime.of(actualYear, 1, 1, 0, 0, 0)
                    .plusMonths(mon).plusDays((long) mday - 1)
                    .plusHours(hour).plusMinutes(min).plusSeconds(sec);
            ZonedDateTime zdt = ldt.atZone(Time.localZoneId());
            // Perl's mktime honors an explicitly supplied isdst flag.  Time::Simple
            // passes isdst=0 after subtracting the current DST hour; Java's default
            // resolution otherwise leaves the value one hour early during DST.
            if (args.size() >= 9) {
                int isdst = args.get(8).getInt();
                if (isdst == 0) {
                    ZoneId zone = Time.localZoneId();
                    int daylightSeconds = zdt.getOffset().getTotalSeconds()
                            - zone.getRules().getStandardOffset(zdt.toInstant()).getTotalSeconds();
                    if (daylightSeconds > 0) {
                        zdt = zdt.plusSeconds(daylightSeconds);
                    }
                }
            }
            return new RuntimeScalar(zdt.toEpochSecond()).getList();
        } catch (Exception e) {
            return new RuntimeScalar(-1).getList();
        }
    }

    public static RuntimeList posix_time(RuntimeArray args, int ctx) {
        return Time.time().getList();
    }

    public static RuntimeList posix_sleep(RuntimeArray args, int ctx) {
        if (args.isEmpty()) {
            return new RuntimeScalar(0).getList();
        }
        return Time.sleep(args.get(0)).getList();
    }

    public static RuntimeList posix_alarm(RuntimeArray args, int ctx) {
        if (args.isEmpty()) {
            return Time.alarm(ctx).getList();
        }
        return Time.alarm(ctx, args.get(0)).getList();
    }

    public static RuntimeList getlogin(RuntimeArray args, int ctx) {
        return org.perlonjava.runtime.nativ.ExtendedNativeUtils.getlogin(ctx).getList();
    }

    public static RuntimeList getpid(RuntimeArray args, int ctx) {
        return new RuntimeScalar(ProcessHandle.current().pid()).getList();
    }

    /**
     * POSIX::_do_exit - immediate process termination without cleanup.
     * Implements POSIX _exit(2) via System.exit() (closest JVM equivalent).
     */
    public static RuntimeList do_exit(RuntimeArray args, int ctx) {
        int exitCode = args.isEmpty() ? 0 : args.get(0).getInt();
        Runtime.getRuntime().halt(exitCode);
        // unreachable
        return new RuntimeList();
    }

    public static RuntimeList getppid(RuntimeArray args, int ctx) {
        return NativeUtils.getppid(ctx).getList();
    }

    public static RuntimeList getuid(RuntimeArray args, int ctx) {
        return NativeUtils.getuid(ctx).getList();
    }

    public static RuntimeList geteuid(RuntimeArray args, int ctx) {
        return NativeUtils.geteuid(ctx).getList();
    }

    public static RuntimeList getgid(RuntimeArray args, int ctx) {
        return NativeUtils.getgid(ctx).getList();
    }

    public static RuntimeList getegid(RuntimeArray args, int ctx) {
        return NativeUtils.getegid(ctx).getList();
    }

    public static RuntimeList getgroups(RuntimeArray args, int ctx) {
        return NativeUtils.getgroups(ctx);
    }

    public static RuntimeList setuid(RuntimeArray args, int ctx) {
        if (args.size() != 1) {
            throw new IllegalArgumentException("Usage: POSIX::setuid(uid)");
        }
        int result = NativeUtils.setuid(args.get(0).getInt());
        return result == 0
                ? new RuntimeScalar(0).getList()
                : RuntimeScalarCache.scalarUndef.getList();
    }

    public static RuntimeList setgid(RuntimeArray args, int ctx) {
        if (args.size() != 1) {
            throw new IllegalArgumentException("Usage: POSIX::setgid(gid)");
        }
        int result = NativeUtils.setgid(args.get(0).getInt());
        return result == 0
                ? new RuntimeScalar(0).getList()
                : RuntimeScalarCache.scalarUndef.getList();
    }

    public static RuntimeList pathconf(RuntimeArray args, int ctx) {
        if (args.size() != 2) {
            throw new IllegalArgumentException("Usage: POSIX::pathconf(path, name)");
        }
        return NativeUtils.pathconf(args.get(0).toString(), args.get(1).getInt()).getList();
    }

    public static RuntimeList getcwd(RuntimeArray args, int ctx) {
        return new RuntimeScalar(RuntimeEnvironment.currentDirectory()).getList();
    }

    /** Runtime-local backing for POSIX.pm's setlocale wrapper. */
    public static RuntimeList setlocale(RuntimeArray args, int ctx) {
        int category = args.isEmpty() ? 0 : args.get(0).getInt();
        RuntimeLocaleState localeState = PerlRuntime.current().regexState().localeState;
        if (args.size() < 2) {
            String current = switch (category) {
                case 0 -> localeState.currentCtype();
                case 5 -> localeState.currentTime();
                default -> localeState.currentCtype();
            };
            return new RuntimeScalar(current).getList();
        }
        String requested = args.get(1).toString();
        if (!isSupportedLocale(requested)) return RuntimeScalarCache.scalarUndef.getList();
        if (category == 0) return new RuntimeScalar(localeState.publishAll(requested)).getList();
        if (category == 2) return new RuntimeScalar(localeState.publishCtype(requested)).getList();
        if (category == 5) return new RuntimeScalar(localeState.publishTime(requested)).getList();
        return new RuntimeScalar(requested).getList();
    }

    private static boolean isSupportedLocale(String name) {
        if (name == null || name.isBlank() || "C".equalsIgnoreCase(name)
                || "POSIX".equalsIgnoreCase(name)) return true;
        String baseName = name.trim().replaceFirst("\\..*$", "").replaceFirst("@.*$", "");
        if ("C".equalsIgnoreCase(baseName) || "POSIX".equalsIgnoreCase(baseName)) return true;
        String languageTag = name.trim().replace('_', '-').replaceFirst("\\..*$", "")
                .replaceFirst("@.*$", "");
        Locale requested = Locale.forLanguageTag(languageTag);
        if (requested.getLanguage().isEmpty()) return false;
        for (Locale available : Locale.getAvailableLocales()) {
            if (available.getLanguage().equalsIgnoreCase(requested.getLanguage())
                    && available.getCountry().equalsIgnoreCase(requested.getCountry())) {
                return true;
            }
        }
        return false;
    }

    public static RuntimeList strerror(RuntimeArray args, int ctx) {
        if (args.isEmpty()) {
            return new RuntimeScalar("").getList();
        }
        int errno = args.get(0).getInt();
        // Return a basic error message - could be enhanced with actual errno mapping
        String msg = "Error " + errno;
        try {
            msg = FFMPosix.get().strerror(errno);
        } catch (Exception e) {
            // Fall back to generic message
        }
        return new RuntimeScalar(msg).getList();
    }

    /**
     * POSIX::isatty($fd) - test whether a file descriptor refers to a terminal.
     * Returns 1 if fd is a tty, 0 otherwise.
     */
    public static RuntimeList posix_isatty(RuntimeArray args, int ctx) {
        if (args.isEmpty()) {
            return new RuntimeScalar(0).getList();
        }
        int fd;
        RuntimeScalar arg = args.get(0);
        // Accept either a fd number or a filehandle (RuntimeIO)
        if (arg.type == RuntimeScalarType.GLOB) {
            RuntimeIO io = arg.getRuntimeIO();
            if (io == null) {
                return new RuntimeScalar(0).getList();
            }
            fd = io.fileno().getInt();
        } else {
            fd = arg.getInt();
        }
        try {
            FFMPosixInterface posix = FFMPosix.get();
            int result = posix.isatty(fd);
            return new RuntimeScalar(result != 0 ? 1 : 0).getList();
        } catch (Exception e) {
            return new RuntimeScalar(0).getList();
        }
    }

    /**
     * POSIX::setsid() - create a new session.
     * Returns the new session ID on success, -1 on failure (sets $!).
     */
    public static RuntimeList posix_setsid(RuntimeArray args, int ctx) {
        try {
            FFMPosixInterface posix = FFMPosix.get();
            int result = posix.setsid();
            if (result == -1) {
                GlobalVariable.getGlobalVariable("main::!").set("Operation not permitted");
                return new RuntimeScalar(-1).getList();
            }
            return new RuntimeScalar(result).getList();
        } catch (Exception e) {
            GlobalVariable.getGlobalVariable("main::!").set(e.getMessage());
            return new RuntimeScalar(-1).getList();
        }
    }

    /**
     * POSIX::ttyname($fd) - get terminal device name.
     * Returns the device name string, or undef on failure.
     */
    public static RuntimeList posix_ttyname(RuntimeArray args, int ctx) {
        if (args.isEmpty()) {
            return RuntimeScalarCache.scalarUndef.getList();
        }
        int fd;
        RuntimeScalar arg = args.get(0);
        if (arg.type == RuntimeScalarType.GLOB) {
            RuntimeIO io = (RuntimeIO) arg.value;
            fd = io.fileno().getInt();
        } else {
            fd = arg.getInt();
        }
        try {
            FFMPosixInterface posix = FFMPosix.get();
            String name = posix.ttyname(fd);
            if (name == null || name.isEmpty()) {
                return RuntimeScalarCache.scalarUndef.getList();
            }
            return new RuntimeScalar(name).getList();
        } catch (Exception e) {
            return RuntimeScalarCache.scalarUndef.getList();
        }
    }

    /**
     * POSIX::dup($fd) - duplicate a file descriptor.
     * Returns the new fd on success, undef on failure (sets $!).
     */
    public static RuntimeList dup(RuntimeArray args, int ctx) {
        if (args.isEmpty()) {
            GlobalVariable.getGlobalVariable("main::!").set("Bad file descriptor");
            return RuntimeScalarCache.scalarUndef.getList();
        }
        int fd = args.get(0).getInt();
        try {
            FFMPosixInterface posix = FFMPosix.get();
            int newFd = posix.nativeDup(fd);
            if (newFd == -1) {
                GlobalVariable.getGlobalVariable("main::!").set("Bad file descriptor");
                return RuntimeScalarCache.scalarUndef.getList();
            }
            return new RuntimeScalar(newFd == 0 ? "0 but true" : (Object) newFd).getList();
        } catch (Exception e) {
            GlobalVariable.getGlobalVariable("main::!").set(e.getMessage());
            return RuntimeScalarCache.scalarUndef.getList();
        }
    }

    /**
     * POSIX::close($fd) - close a file descriptor.
     * Returns 1 on success, undef on failure (sets $!).
     */
    public static RuntimeList posix_close(RuntimeArray args, int ctx) {
        if (args.isEmpty()) {
            GlobalVariable.getGlobalVariable("main::!").set("Bad file descriptor");
            return RuntimeScalarCache.scalarUndef.getList();
        }
        int fd = args.get(0).getInt();

        // Java-backed filehandles use virtual descriptors.  Closing the same
        // integer through libc could close an unrelated JVM descriptor, while
        // leaving the Perl socket or file open.
        RuntimeIO managed = lookupByFd(fd);
        if (managed != null && managed.ioHandle != null) {
            RuntimeScalar result = managed.close();
            IOOperator.unregisterFileDescriptor(fd);
            if (!result.getBoolean()) {
                GlobalVariable.getGlobalVariable("main::!").set("Bad file descriptor");
                return RuntimeScalarCache.scalarUndef.getList();
            }
            return new RuntimeScalar("0 but true").getList();
        }

        try {
            FFMPosixInterface posix = FFMPosix.get();
            int result = posix.nativeClose(fd);
            if (result == -1) {
                GlobalVariable.getGlobalVariable("main::!").set("Bad file descriptor");
                return RuntimeScalarCache.scalarUndef.getList();
            }
            return new RuntimeScalar("0 but true").getList();
        } catch (Exception e) {
            GlobalVariable.getGlobalVariable("main::!").set(e.getMessage());
            return RuntimeScalarCache.scalarUndef.getList();
        }
    }

    // ---------------------------------------------------------------
    // POSIX::Termios backend methods
    // ---------------------------------------------------------------
    // The termios state is stored as a byte[] in the Perl blessed hashref's
    // "_data" key.  The byte array has TERMIOS_SIZE bytes matching the native
    // struct termios layout for the current platform.

    private static final boolean IS_MACOS_TERMIOS;
    private static final int TERMIOS_SIZE;
    // struct termios field offsets and sizes differ between macOS and Linux.
    // macOS: fields are unsigned long (8 bytes); Linux: tcflag_t (4 bytes).
    private static final int IFLAG_OFF;
    private static final int OFLAG_OFF;
    private static final int CFLAG_OFF;
    private static final int LFLAG_OFF;
    private static final int CC_OFF;
    private static final int CC_LEN;
    private static final int ISPEED_OFF; // macOS only
    private static final int OSPEED_OFF; // macOS only
    private static final int FLAG_SIZE;  // bytes per flag field (8 macOS, 4 Linux)

    static {
        String os = System.getProperty("os.name", "").toLowerCase();
        IS_MACOS_TERMIOS = os.contains("mac") || os.contains("darwin");
        if (IS_MACOS_TERMIOS) {
            TERMIOS_SIZE = 72;
            IFLAG_OFF = 0;
            OFLAG_OFF = 8;
            CFLAG_OFF = 16;
            LFLAG_OFF = 24;
            CC_OFF = 32;
            CC_LEN = 20;
            ISPEED_OFF = 52;
            OSPEED_OFF = 60;
            FLAG_SIZE = 8;
        } else {
            TERMIOS_SIZE = 60;
            IFLAG_OFF = 0;
            OFLAG_OFF = 4;
            CFLAG_OFF = 8;
            LFLAG_OFF = 12;
            CC_OFF = 17; // c_line is at 16 (1 byte), c_cc starts at 17
            CC_LEN = 32;
            ISPEED_OFF = -1; // not separate on Linux — stored in cflag
            OSPEED_OFF = -1;
            FLAG_SIZE = 4;
        }
    }

    /**
     * POSIX::Termios::_new() — allocate a zeroed termios buffer and return it
     * as a string (byte buffer packed in a scalar).
     */
    public static RuntimeList termios_new(RuntimeArray args, int ctx) {
        byte[] buf = new byte[TERMIOS_SIZE];
        return new RuntimeScalar(new String(buf, java.nio.charset.StandardCharsets.ISO_8859_1)).getList();
    }

    /**
     * POSIX::Termios::_getattr($self, $fd) — call tcgetattr and fill the buffer.
     * $self is the byte-string scalar stored in the blessed hash.
     */
    public static RuntimeList termios_getattr(RuntimeArray args, int ctx) {
        if (args.size() < 2) {
            GlobalVariable.getGlobalVariable("main::!").set("Bad file descriptor");
            return RuntimeScalarCache.scalarUndef.getList();
        }
        String datStr = args.get(0).toString();
        int fd = args.get(1).getInt();
        byte[] buf = datStr.length() >= TERMIOS_SIZE
                ? datStr.substring(0, TERMIOS_SIZE).getBytes(java.nio.charset.StandardCharsets.ISO_8859_1)
                : new byte[TERMIOS_SIZE];
        try {
            FFMPosixInterface posix = FFMPosix.get();
            int rc = posix.tcgetattr(fd, buf);
            if (rc == -1) {
                GlobalVariable.getGlobalVariable("main::!").set("Not a typewriter");
                return RuntimeScalarCache.scalarUndef.getList();
            }
            // Return the updated buffer as a byte string + "0 but true"
            RuntimeList result = new RuntimeList();
            result.add(new RuntimeScalar(new String(buf, java.nio.charset.StandardCharsets.ISO_8859_1)));
            result.add(new RuntimeScalar("0 but true"));
            return result;
        } catch (Exception e) {
            GlobalVariable.getGlobalVariable("main::!").set(e.getMessage());
            return RuntimeScalarCache.scalarUndef.getList();
        }
    }

    /**
     * POSIX::Termios::_setattr($self, $fd, $action) — call tcsetattr.
     */
    public static RuntimeList termios_setattr(RuntimeArray args, int ctx) {
        if (args.size() < 3) {
            GlobalVariable.getGlobalVariable("main::!").set("Bad file descriptor");
            return RuntimeScalarCache.scalarUndef.getList();
        }
        String datStr = args.get(0).toString();
        int fd = args.get(1).getInt();
        int action = args.get(2).getInt();
        byte[] buf = datStr.length() >= TERMIOS_SIZE
                ? datStr.substring(0, TERMIOS_SIZE).getBytes(java.nio.charset.StandardCharsets.ISO_8859_1)
                : new byte[TERMIOS_SIZE];
        try {
            FFMPosixInterface posix = FFMPosix.get();
            int rc = posix.tcsetattr(fd, action, buf);
            if (rc == -1) {
                GlobalVariable.getGlobalVariable("main::!").set("Not a typewriter");
                return RuntimeScalarCache.scalarUndef.getList();
            }
            return new RuntimeScalar("0 but true").getList();
        } catch (Exception e) {
            GlobalVariable.getGlobalVariable("main::!").set(e.getMessage());
            return RuntimeScalarCache.scalarUndef.getList();
        }
    }

    // Helper: read a flag field from the byte buffer
    private static long getFlag(byte[] buf, int offset) {
        java.nio.ByteBuffer bb = java.nio.ByteBuffer.wrap(buf).order(java.nio.ByteOrder.nativeOrder());
        if (FLAG_SIZE == 8) {
            return bb.getLong(offset);
        } else {
            return Integer.toUnsignedLong(bb.getInt(offset));
        }
    }

    // Helper: write a flag field to the byte buffer
    private static void setFlag(byte[] buf, int offset, long value) {
        java.nio.ByteBuffer bb = java.nio.ByteBuffer.wrap(buf).order(java.nio.ByteOrder.nativeOrder());
        if (FLAG_SIZE == 8) {
            bb.putLong(offset, value);
        } else {
            bb.putInt(offset, (int) value);
        }
    }

    public static RuntimeList termios_getiflag(RuntimeArray args, int ctx) {
        byte[] buf = args.get(0).toString().getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
        return new RuntimeScalar(getFlag(buf, IFLAG_OFF)).getList();
    }

    public static RuntimeList termios_getoflag(RuntimeArray args, int ctx) {
        byte[] buf = args.get(0).toString().getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
        return new RuntimeScalar(getFlag(buf, OFLAG_OFF)).getList();
    }

    public static RuntimeList termios_getcflag(RuntimeArray args, int ctx) {
        byte[] buf = args.get(0).toString().getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
        return new RuntimeScalar(getFlag(buf, CFLAG_OFF)).getList();
    }

    public static RuntimeList termios_getlflag(RuntimeArray args, int ctx) {
        byte[] buf = args.get(0).toString().getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
        return new RuntimeScalar(getFlag(buf, LFLAG_OFF)).getList();
    }

    public static RuntimeList termios_getcc(RuntimeArray args, int ctx) {
        if (args.size() < 2) return RuntimeScalarCache.scalarUndef.getList();
        byte[] buf = args.get(0).toString().getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
        int idx = args.get(1).getInt();
        if (idx < 0 || idx >= CC_LEN) return RuntimeScalarCache.scalarUndef.getList();
        return new RuntimeScalar(buf[CC_OFF + idx] & 0xFF).getList();
    }

    public static RuntimeList termios_setiflag(RuntimeArray args, int ctx) {
        if (args.size() < 2) return RuntimeScalarCache.scalarUndef.getList();
        byte[] buf = args.get(0).toString().getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
        setFlag(buf, IFLAG_OFF, args.get(1).getLong());
        RuntimeList result = new RuntimeList();
        result.add(new RuntimeScalar(new String(buf, java.nio.charset.StandardCharsets.ISO_8859_1)));
        result.add(new RuntimeScalar("0 but true"));
        return result;
    }

    public static RuntimeList termios_setoflag(RuntimeArray args, int ctx) {
        if (args.size() < 2) return RuntimeScalarCache.scalarUndef.getList();
        byte[] buf = args.get(0).toString().getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
        setFlag(buf, OFLAG_OFF, args.get(1).getLong());
        RuntimeList result = new RuntimeList();
        result.add(new RuntimeScalar(new String(buf, java.nio.charset.StandardCharsets.ISO_8859_1)));
        result.add(new RuntimeScalar("0 but true"));
        return result;
    }

    public static RuntimeList termios_setcflag(RuntimeArray args, int ctx) {
        if (args.size() < 2) return RuntimeScalarCache.scalarUndef.getList();
        byte[] buf = args.get(0).toString().getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
        setFlag(buf, CFLAG_OFF, args.get(1).getLong());
        RuntimeList result = new RuntimeList();
        result.add(new RuntimeScalar(new String(buf, java.nio.charset.StandardCharsets.ISO_8859_1)));
        result.add(new RuntimeScalar("0 but true"));
        return result;
    }

    public static RuntimeList termios_setlflag(RuntimeArray args, int ctx) {
        if (args.size() < 2) return RuntimeScalarCache.scalarUndef.getList();
        byte[] buf = args.get(0).toString().getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
        setFlag(buf, LFLAG_OFF, args.get(1).getLong());
        RuntimeList result = new RuntimeList();
        result.add(new RuntimeScalar(new String(buf, java.nio.charset.StandardCharsets.ISO_8859_1)));
        result.add(new RuntimeScalar("0 but true"));
        return result;
    }

    public static RuntimeList termios_setcc(RuntimeArray args, int ctx) {
        if (args.size() < 3) return RuntimeScalarCache.scalarUndef.getList();
        byte[] buf = args.get(0).toString().getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
        int idx = args.get(1).getInt();
        int val = args.get(2).getInt();
        if (idx < 0 || idx >= CC_LEN) return RuntimeScalarCache.scalarUndef.getList();
        buf[CC_OFF + idx] = (byte) val;
        RuntimeList result = new RuntimeList();
        result.add(new RuntimeScalar(new String(buf, java.nio.charset.StandardCharsets.ISO_8859_1)));
        result.add(new RuntimeScalar("0 but true"));
        return result;
    }

    public static RuntimeList termios_getispeed(RuntimeArray args, int ctx) {
        byte[] buf = args.get(0).toString().getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
        if (IS_MACOS_TERMIOS) {
            java.nio.ByteBuffer bb = java.nio.ByteBuffer.wrap(buf).order(java.nio.ByteOrder.nativeOrder());
            return new RuntimeScalar(bb.getLong(ISPEED_OFF)).getList();
        }
        // Linux: speed is encoded in cflag — extract with cfgetispeed equivalent
        // For simplicity, return cflag & CBAUD mask
        return new RuntimeScalar(getFlag(buf, CFLAG_OFF) & 0x100F).getList();
    }

    public static RuntimeList termios_getospeed(RuntimeArray args, int ctx) {
        byte[] buf = args.get(0).toString().getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
        if (IS_MACOS_TERMIOS) {
            java.nio.ByteBuffer bb = java.nio.ByteBuffer.wrap(buf).order(java.nio.ByteOrder.nativeOrder());
            return new RuntimeScalar(bb.getLong(OSPEED_OFF)).getList();
        }
        return new RuntimeScalar(getFlag(buf, CFLAG_OFF) & 0x100F).getList();
    }

    public static RuntimeList termios_setispeed(RuntimeArray args, int ctx) {
        if (args.size() < 2) return RuntimeScalarCache.scalarUndef.getList();
        byte[] buf = args.get(0).toString().getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
        long speed = args.get(1).getLong();
        if (IS_MACOS_TERMIOS) {
            java.nio.ByteBuffer bb = java.nio.ByteBuffer.wrap(buf).order(java.nio.ByteOrder.nativeOrder());
            bb.putLong(ISPEED_OFF, speed);
        }
        RuntimeList result = new RuntimeList();
        result.add(new RuntimeScalar(new String(buf, java.nio.charset.StandardCharsets.ISO_8859_1)));
        result.add(new RuntimeScalar("0 but true"));
        return result;
    }

    public static RuntimeList termios_setospeed(RuntimeArray args, int ctx) {
        if (args.size() < 2) return RuntimeScalarCache.scalarUndef.getList();
        byte[] buf = args.get(0).toString().getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
        long speed = args.get(1).getLong();
        if (IS_MACOS_TERMIOS) {
            java.nio.ByteBuffer bb = java.nio.ByteBuffer.wrap(buf).order(java.nio.ByteOrder.nativeOrder());
            bb.putLong(OSPEED_OFF, speed);
        }
        RuntimeList result = new RuntimeList();
        result.add(new RuntimeScalar(new String(buf, java.nio.charset.StandardCharsets.ISO_8859_1)));
        result.add(new RuntimeScalar("0 but true"));
        return result;
    }

    // ---------------------------------------------------------------
    // Termios constants (platform-specific)
    // ---------------------------------------------------------------

    public static RuntimeList const_TCSANOW(RuntimeArray a, int c)   { return new RuntimeScalar(0).getList(); }
    public static RuntimeList const_TCSADRAIN(RuntimeArray a, int c)  { return new RuntimeScalar(1).getList(); }
    public static RuntimeList const_TCSAFLUSH(RuntimeArray a, int c)  { return new RuntimeScalar(2).getList(); }

    // c_lflag bits
    public static RuntimeList const_ECHO(RuntimeArray a, int c)    { return new RuntimeScalar(IS_MACOS_TERMIOS ? 0x00000008L : 0x00000008L).getList(); }
    public static RuntimeList const_ECHOE(RuntimeArray a, int c)   { return new RuntimeScalar(IS_MACOS_TERMIOS ? 0x00000002L : 0x00000010L).getList(); }
    public static RuntimeList const_ECHOK(RuntimeArray a, int c)   { return new RuntimeScalar(IS_MACOS_TERMIOS ? 0x00000004L : 0x00000020L).getList(); }
    public static RuntimeList const_ECHONL(RuntimeArray a, int c)  { return new RuntimeScalar(IS_MACOS_TERMIOS ? 0x00000010L : 0x00000040L).getList(); }
    public static RuntimeList const_ICANON(RuntimeArray a, int c)  { return new RuntimeScalar(IS_MACOS_TERMIOS ? 0x00000100L : 0x00000002L).getList(); }
    public static RuntimeList const_IEXTEN(RuntimeArray a, int c)  { return new RuntimeScalar(IS_MACOS_TERMIOS ? 0x00000400L : 0x00008000L).getList(); }
    public static RuntimeList const_ISIG(RuntimeArray a, int c)    { return new RuntimeScalar(IS_MACOS_TERMIOS ? 0x00000080L : 0x00000001L).getList(); }

    // c_iflag bits
    public static RuntimeList const_BRKINT(RuntimeArray a, int c)  { return new RuntimeScalar(IS_MACOS_TERMIOS ? 0x00000002L : 0x00000002L).getList(); }
    public static RuntimeList const_ICRNL(RuntimeArray a, int c)   { return new RuntimeScalar(IS_MACOS_TERMIOS ? 0x00000100L : 0x00000100L).getList(); }
    public static RuntimeList const_INPCK(RuntimeArray a, int c)   { return new RuntimeScalar(IS_MACOS_TERMIOS ? 0x00000010L : 0x00000010L).getList(); }
    public static RuntimeList const_ISTRIP(RuntimeArray a, int c)  { return new RuntimeScalar(IS_MACOS_TERMIOS ? 0x00000020L : 0x00000020L).getList(); }
    public static RuntimeList const_IXON(RuntimeArray a, int c)    { return new RuntimeScalar(IS_MACOS_TERMIOS ? 0x00000200L : 0x00000400L).getList(); }

    // c_oflag bits
    public static RuntimeList const_OPOST(RuntimeArray a, int c)   { return new RuntimeScalar(IS_MACOS_TERMIOS ? 0x00000001L : 0x00000001L).getList(); }

    // c_cflag bits
    public static RuntimeList const_CS8(RuntimeArray a, int c)     { return new RuntimeScalar(IS_MACOS_TERMIOS ? 0x00000300L : 0x00000030L).getList(); }
    public static RuntimeList const_CSIZE(RuntimeArray a, int c)   { return new RuntimeScalar(IS_MACOS_TERMIOS ? 0x00000300L : 0x00000030L).getList(); }
    public static RuntimeList const_PARENB(RuntimeArray a, int c)  { return new RuntimeScalar(IS_MACOS_TERMIOS ? 0x00001000L : 0x00000100L).getList(); }

    // c_cc indices
    public static RuntimeList const_VEOF(RuntimeArray a, int c)    { return new RuntimeScalar(IS_MACOS_TERMIOS ? 0 : 4).getList(); }
    public static RuntimeList const_VEOL(RuntimeArray a, int c)    { return new RuntimeScalar(IS_MACOS_TERMIOS ? 1 : 11).getList(); }
    public static RuntimeList const_VERASE(RuntimeArray a, int c)  { return new RuntimeScalar(IS_MACOS_TERMIOS ? 3 : 2).getList(); }
    public static RuntimeList const_VINTR(RuntimeArray a, int c)   { return new RuntimeScalar(IS_MACOS_TERMIOS ? 8 : 0).getList(); }
    public static RuntimeList const_VKILL(RuntimeArray a, int c)   { return new RuntimeScalar(IS_MACOS_TERMIOS ? 5 : 3).getList(); }
    public static RuntimeList const_VMIN(RuntimeArray a, int c)    { return new RuntimeScalar(IS_MACOS_TERMIOS ? 16 : 6).getList(); }
    public static RuntimeList const_VQUIT(RuntimeArray a, int c)   { return new RuntimeScalar(IS_MACOS_TERMIOS ? 9 : 1).getList(); }
    public static RuntimeList const_VSTART(RuntimeArray a, int c)  { return new RuntimeScalar(IS_MACOS_TERMIOS ? 12 : 8).getList(); }
    public static RuntimeList const_VSTOP(RuntimeArray a, int c)   { return new RuntimeScalar(IS_MACOS_TERMIOS ? 13 : 9).getList(); }
    public static RuntimeList const_VSUSP(RuntimeArray a, int c)   { return new RuntimeScalar(IS_MACOS_TERMIOS ? 10 : 10).getList(); }
    public static RuntimeList const_VTIME(RuntimeArray a, int c)   { return new RuntimeScalar(IS_MACOS_TERMIOS ? 17 : 5).getList(); }

    /**
     * POSIX access() - check file accessibility.
     * Arguments: path, mode
     * mode is a bitmask: F_OK (0) = exists, R_OK (4) = readable, W_OK (2) = writable, X_OK (1) = executable
     * Returns 0 on success, -1 on failure.
     */
    public static RuntimeList access(RuntimeArray args, int ctx) {
        if (args.size() < 2) {
            return new RuntimeScalar(-1).getList();
        }
        String path = args.get(0).toString();
        int mode = args.get(1).getInt();
        
        java.io.File file = new java.io.File(path);
        
        // F_OK (0) - test for existence
        if (!file.exists()) {
            return new RuntimeScalar(-1).getList();
        }
        
        // Check requested permissions
        if ((mode & 4) != 0 && !file.canRead()) {
            return new RuntimeScalar(-1).getList();
        }
        if ((mode & 2) != 0 && !file.canWrite()) {
            return new RuntimeScalar(-1).getList();
        }
        if ((mode & 1) != 0 && !file.canExecute()) {
            return new RuntimeScalar(-1).getList();
        }
        
        // Return "0 but true" for success - this is 0 numerically but true in boolean context
        return new RuntimeScalar("0 but true").getList();
    }

    /**
     * POSIX mkfifo() - create a named pipe (FIFO).
     * Arguments: path, mode (e.g. 0700)
     * Returns true on success, undef on failure (and sets $!).
     */
    public static RuntimeList posix_mkfifo(RuntimeArray args, int ctx) {
        if (args.size() < 2) {
            GlobalVariable.getGlobalVariable("main::!").set("Bad arguments to mkfifo");
            return RuntimeScalarCache.scalarUndef.getList();
        }
        String path = args.get(0).toString();
        int mode = args.get(1).getInt();
        var posix = FFMPosix.get();
        int result = posix.mkfifo(path, mode);
        if (result == -1) {
            GlobalVariable.getGlobalVariable("main::!").set(posix.strerror(posix.errno()));
            return RuntimeScalarCache.scalarUndef.getList();
        }
        // Real Perl returns "0 but true" — true in boolean, 0 numerically.
        return new RuntimeScalar("0 but true").getList();
    }

    // ==================== Low-level FD Operations ====================

    /**
     * POSIX::pipe() - create a pipe.
     * Returns (read_fd, write_fd) on success, empty list on failure.
     */
    public static RuntimeList posix_pipe(RuntimeArray args, int ctx) {
        try {
            var posix = FFMPosix.get();
            int[] fds = new int[2];
            int result = posix.pipe(fds);
            if (result == -1) {
                GlobalVariable.getGlobalVariable("main::!").set(posix.strerror(posix.errno()));
                return new RuntimeList();
            }
            RuntimeList list = new RuntimeList();
            list.add(new RuntimeScalar(fds[0]));
            list.add(new RuntimeScalar(fds[1]));
            return list;
        } catch (Exception e) {
            GlobalVariable.getGlobalVariable("main::!").set(e.getMessage());
            return new RuntimeList();
        }
    }

    /**
     * POSIX::dup(fd) - duplicate a file descriptor.
     * Returns new fd on success, undef on failure.
     */
    public static RuntimeList posix_dup(RuntimeArray args, int ctx) {
        if (args.isEmpty()) {
            GlobalVariable.getGlobalVariable("main::!").set("Bad file descriptor");
            return RuntimeScalarCache.scalarUndef.getList();
        }
        int fd = args.get(0).getInt();

        // Prefer PerlOnJava's virtual descriptor table.  Java socket channels
        // and ordinary RuntimeIO handles do not expose their raw OS fd, and a
        // libc dup() of the same integer may duplicate an unrelated JVM fd.
        if (lookupByFd(fd) != null) {
            int duplicateFd = IOOperator.duplicateFileDescriptor(fd);
            if (duplicateFd < 0) {
                GlobalVariable.getGlobalVariable("main::!").set("Bad file descriptor");
                return RuntimeScalarCache.scalarUndef.getList();
            }
            return new RuntimeScalar(duplicateFd).getList();
        }

        try {
            var posix = FFMPosix.get();
            int result = posix.dup(fd);
            if (result == -1) {
                GlobalVariable.getGlobalVariable("main::!").set(posix.strerror(posix.errno()));
                return RuntimeScalarCache.scalarUndef.getList();
            }
            return new RuntimeScalar(result).getList();
        } catch (Exception e) {
            GlobalVariable.getGlobalVariable("main::!").set(e.getMessage());
            return RuntimeScalarCache.scalarUndef.getList();
        }
    }

    /**
     * POSIX::open(path, flags [, mode]) - open a file using native OS call.
     * Returns fd on success, undef on failure.
     */
    public static RuntimeList posix_open(RuntimeArray args, int ctx) {
        if (args.isEmpty()) {
            GlobalVariable.getGlobalVariable("main::!").set("Bad file descriptor");
            return RuntimeScalarCache.scalarUndef.getList();
        }
        String path = args.get(0).toString();
        int flags = args.size() > 1 ? args.get(1).getInt() : 0; // O_RDONLY
        int mode = args.size() > 2 ? args.get(2).getInt() : 0666;
        try {
            var posix = FFMPosix.get();
            int result = posix.open(path, flags, mode);
            if (result == -1) {
                GlobalVariable.getGlobalVariable("main::!").set(posix.strerror(posix.errno()));
                return RuntimeScalarCache.scalarUndef.getList();
            }
            return new RuntimeScalar(result == 0 ? "0 but true" : (Object) result).getList();
        } catch (Exception e) {
            GlobalVariable.getGlobalVariable("main::!").set(e.getMessage());
            return RuntimeScalarCache.scalarUndef.getList();
        }
    }

    /**
     * POSIX::read(fd, buf, nbytes) - read from a file descriptor.
     * Reads into the second argument (buffer scalar).
     * Returns number of bytes read, 0 at EOF, undef on error.
     */
    public static RuntimeList posix_read(RuntimeArray args, int ctx) {
        if (args.size() < 3) {
            GlobalVariable.getGlobalVariable("main::!").set("Bad file descriptor");
            return RuntimeScalarCache.scalarUndef.getList();
        }
        int fd = args.get(0).getInt();
        int nbytes = args.get(2).getInt();
        try {
            var posix = FFMPosix.get();
            byte[] buf = new byte[nbytes];
            long result = posix.read(fd, buf, nbytes);
            if (result == -1) {
                GlobalVariable.getGlobalVariable("main::!").set(posix.strerror(posix.errno()));
                return RuntimeScalarCache.scalarUndef.getList();
            }
            // Set the buffer (args[1]) to the data read
            if (result > 0) {
                args.get(1).set(new String(buf, 0, (int) result));
            } else {
                args.get(1).set("");
            }
            return new RuntimeScalar(result == 0 ? "0 but true" : (Object) result).getList();
        } catch (Exception e) {
            GlobalVariable.getGlobalVariable("main::!").set(e.getMessage());
            return RuntimeScalarCache.scalarUndef.getList();
        }
    }

    /**
     * POSIX::write(fd, buf, nbytes) - write to a file descriptor.
     * Returns number of bytes written, undef on error.
     */
    public static RuntimeList posix_write(RuntimeArray args, int ctx) {
        if (args.size() < 3) {
            GlobalVariable.getGlobalVariable("main::!").set("Bad file descriptor");
            return RuntimeScalarCache.scalarUndef.getList();
        }
        int fd = args.get(0).getInt();
        String data = args.get(1).toString();
        int nbytes = args.get(2).getInt();
        try {
            var posix = FFMPosix.get();
            byte[] buf = data.getBytes();
            int writeLen = Math.min(nbytes, buf.length);
            long result = posix.write(fd, buf, writeLen);
            if (result == -1) {
                GlobalVariable.getGlobalVariable("main::!").set(posix.strerror(posix.errno()));
                return RuntimeScalarCache.scalarUndef.getList();
            }
            return new RuntimeScalar(result == 0 ? "0 but true" : (Object) result).getList();
        } catch (Exception e) {
            GlobalVariable.getGlobalVariable("main::!").set(e.getMessage());
            return RuntimeScalarCache.scalarUndef.getList();
        }
    }

    /**
     * POSIX::lseek(fd, offset, whence) - seek on a file descriptor.
     * Returns resulting offset, undef on error.
     */
    public static RuntimeList posix_lseek(RuntimeArray args, int ctx) {
        if (args.size() < 3) {
            GlobalVariable.getGlobalVariable("main::!").set("Bad file descriptor");
            return RuntimeScalarCache.scalarUndef.getList();
        }
        int fd = args.get(0).getInt();
        long offset = args.get(1).getLong();
        int whence = args.get(2).getInt();
        try {
            var posix = FFMPosix.get();
            long result = posix.lseek(fd, offset, whence);
            if (result == -1) {
                GlobalVariable.getGlobalVariable("main::!").set(posix.strerror(posix.errno()));
                return RuntimeScalarCache.scalarUndef.getList();
            }
            return new RuntimeScalar(result == 0 ? "0 but true" : (Object) result).getList();
        } catch (Exception e) {
            GlobalVariable.getGlobalVariable("main::!").set(e.getMessage());
            return RuntimeScalarCache.scalarUndef.getList();
        }
    }

    /**
     * POSIX::fcntl(fd, cmd, arg) - file control.
     * Returns result, undef on error.
     */
    public static RuntimeList posix_fcntl(RuntimeArray args, int ctx) {
        if (args.size() < 2) {
            GlobalVariable.getGlobalVariable("main::!").set("Bad file descriptor");
            return RuntimeScalarCache.scalarUndef.getList();
        }
        int fd = args.get(0).getInt();
        int cmd = args.get(1).getInt();
        int arg = args.size() > 2 ? args.get(2).getInt() : 0;
        try {
            var posix = FFMPosix.get();
            int result = posix.fcntl(fd, cmd, arg);
            if (result == -1) {
                GlobalVariable.getGlobalVariable("main::!").set(posix.strerror(posix.errno()));
                return RuntimeScalarCache.scalarUndef.getList();
            }
            return new RuntimeScalar(result == 0 ? "0 but true" : (Object) result).getList();
        } catch (Exception e) {
            GlobalVariable.getGlobalVariable("main::!").set(e.getMessage());
            return RuntimeScalarCache.scalarUndef.getList();
        }
    }

    /**
     * POSIX dup2(oldfd, newfd) - duplicate a file descriptor onto a specific fd.
     * Used by IO::Socket::IP to replace a socket's underlying fd.
     * Returns newfd on success, undef on failure (sets $!).
     */
    public static RuntimeList dup2(RuntimeArray args, int ctx) {
        if (args.size() < 2) {
            GlobalVariable.getGlobalVariable("main::!").set("Bad file descriptor");
            return RuntimeScalarCache.scalarUndef.getList();
        }

        int oldFd = args.get(0).getInt();
        int newFd = args.get(1).getInt();

        // If same fd, just validate and return
        if (oldFd == newFd) {
            RuntimeIO source = lookupByFd(oldFd);
            if (source == null) {
                GlobalVariable.getGlobalVariable("main::!").set("Bad file descriptor");
                return RuntimeScalarCache.scalarUndef.getList();
            }
            return new RuntimeScalar(newFd == 0 ? "0 but true" : (Object) newFd).getList();
        }

        // Look up source
        RuntimeIO source = lookupByFd(oldFd);
        if (source == null || source.ioHandle == null) {
            GlobalVariable.getGlobalVariable("main::!").set("Bad file descriptor");
            return RuntimeScalarCache.scalarUndef.getList();
        }

        // Look up target — we want to reuse the existing RuntimeIO object so that
        // any Perl variables (globs) pointing to it continue to work after dup2.
        RuntimeIO target = lookupByFd(newFd);

        // Close the target's old ioHandle (but keep the RuntimeIO shell)
        if (target != null && target.ioHandle != null) {
            target.ioHandle.close();
        }

        // Create the duplicate handle
        IOHandle sourceHandle = source.ioHandle;
        IOHandle dupHandle;

        if (sourceHandle instanceof DupIOHandle existingDup) {
            // Source is already a DupIOHandle — add another dup at the target fd
            dupHandle = DupIOHandle.addDupAt(existingDup, newFd);
        } else {
            // First dup — wrap both source and target in DupIOHandles
            int origFd = source.getAssignedFileno();
            if (origFd < 0) origFd = oldFd;
            DupIOHandle[] pair = DupIOHandle.createPairAt(sourceHandle, origFd, newFd);
            source.replaceIOHandle(pair[0]); // Replace source's handle with ref-counted wrapper
            dupHandle = pair[1];
        }

        if (target != null) {
            // Reuse existing RuntimeIO — just replace its ioHandle in-place.
            // This preserves references from Perl glob variables.
            target.replaceIOHandle(dupHandle);
        } else {
            // No existing RuntimeIO at newFd — create a fresh one
            target = new RuntimeIO();
            target.replaceIOHandle(dupHandle);
            target.registerExternalFd(newFd);
            IOOperator.registerFileDescriptor(newFd, target);
        }

        // If targeting fd 0/1/2, update the static handles
        switch (newFd) {
            case 0 -> RuntimeIO.setStdin(target);
            case 1 -> RuntimeIO.setStdout(target);
            case 2 -> RuntimeIO.setStderr(target);
        }

        return new RuntimeScalar(newFd == 0 ? "0 but true" : (Object) newFd).getList();
    }

    /**
     * Look up a RuntimeIO by fd number, including the standard handles.
     */
    private static RuntimeIO lookupByFd(int fd) {
        RuntimeIO rio = RuntimeIO.getByFileno(fd);
        if (rio != null) return rio;
        return switch (fd) {
            case 0 -> RuntimeIO.getStdin();
            case 1 -> RuntimeIO.getStdout();
            case 2 -> RuntimeIO.getStderr();
            default -> null;
        };
    }

    // POSIX access() constants
    public static RuntimeList const_F_OK(RuntimeArray args, int ctx) {
        return new RuntimeScalar(0).getList();  // F_OK = test for existence
    }

    public static RuntimeList const_R_OK(RuntimeArray args, int ctx) {
        return new RuntimeScalar(4).getList();  // R_OK = test for read permission
    }

    public static RuntimeList const_W_OK(RuntimeArray args, int ctx) {
        return new RuntimeScalar(2).getList();  // W_OK = test for write permission
    }

    public static RuntimeList const_X_OK(RuntimeArray args, int ctx) {
        return new RuntimeScalar(1).getList();  // X_OK = test for execute permission
    }

    // POSIX seek constants
    public static RuntimeList const_SEEK_SET(RuntimeArray args, int ctx) {
        return new RuntimeScalar(0).getList();
    }

    public static RuntimeList const_SEEK_CUR(RuntimeArray args, int ctx) {
        return new RuntimeScalar(1).getList();
    }

    public static RuntimeList const_SEEK_END(RuntimeArray args, int ctx) {
        return new RuntimeScalar(2).getList();
    }

    // C long is 32 bits on Windows (including 64-bit Windows) and follows
    // the pointer width on the supported Unix platforms.
    public static RuntimeList const_LONG_MAX(RuntimeArray args, int ctx) {
        String os = System.getProperty("os.name", "").toLowerCase();
        String model = System.getProperty("sun.arch.data.model", "64");
        long max = os.startsWith("windows") || "32".equals(model)
                ? Integer.MAX_VALUE
                : Long.MAX_VALUE;
        return new RuntimeScalar(max).getList();
    }

    // Fcntl constants
    public static RuntimeList const_F_DUPFD(RuntimeArray a, int c) { return new RuntimeScalar(0).getList(); }
    public static RuntimeList const_F_GETFD(RuntimeArray a, int c) { return new RuntimeScalar(1).getList(); }
    public static RuntimeList const_F_SETFD(RuntimeArray a, int c) { return new RuntimeScalar(2).getList(); }
    public static RuntimeList const_F_GETFL(RuntimeArray a, int c) { return new RuntimeScalar(3).getList(); }
    public static RuntimeList const_F_SETFL(RuntimeArray a, int c) { return new RuntimeScalar(4).getList(); }
    public static RuntimeList const_FD_CLOEXEC(RuntimeArray a, int c) { return new RuntimeScalar(1).getList(); }
    public static RuntimeList const_O_NONBLOCK(RuntimeArray a, int c) {
        // Managed Windows sockets use the portable 04000 marker; Darwin
        // native descriptors use the platform's real value (4).
        return new RuntimeScalar(IS_MAC ? 4 : 04000).getList();
    }

    // POSIX wait status macros
    // In Unix, wait() returns a status where:
    // - If exited normally: bits 8-15 = exit code, bits 0-7 = 0
    // - If signaled: bits 0-6 = signal number, bit 7 = core dump flag
    // - If stopped: bits 8-15 = stop signal, bits 0-7 = 0x7f

    /**
     * WIFEXITED($status) - returns true if the child process exited normally
     */
    public static RuntimeList wifexited(RuntimeArray args, int ctx) {
        if (args.isEmpty()) {
            return new RuntimeScalar(0).getList();
        }
        int status = args.get(0).getInt();
        // WIFEXITED: (status & 0x7f) == 0
        boolean exited = (status & 0x7f) == 0;
        return new RuntimeScalar(exited ? 1 : 0).getList();
    }

    /**
     * WEXITSTATUS($status) - returns the exit code if WIFEXITED is true
     */
    public static RuntimeList wexitstatus(RuntimeArray args, int ctx) {
        if (args.isEmpty()) {
            return new RuntimeScalar(0).getList();
        }
        int status = args.get(0).getInt();
        // WEXITSTATUS: (status >> 8) & 0xff
        int exitCode = (status >> 8) & 0xff;
        return new RuntimeScalar(exitCode).getList();
    }

    /**
     * WIFSIGNALED($status) - returns true if the child was killed by a signal
     */
    public static RuntimeList wifsignaled(RuntimeArray args, int ctx) {
        if (args.isEmpty()) {
            return new RuntimeScalar(0).getList();
        }
        int status = args.get(0).getInt();
        // WIFSIGNALED: (status & 0x7f) > 0 && (status & 0x7f) < 0x7f
        int sigBits = status & 0x7f;
        boolean signaled = sigBits > 0 && sigBits < 0x7f;
        return new RuntimeScalar(signaled ? 1 : 0).getList();
    }

    /**
     * WTERMSIG($status) - returns the signal number that killed the child
     */
    public static RuntimeList wtermsig(RuntimeArray args, int ctx) {
        if (args.isEmpty()) {
            return new RuntimeScalar(0).getList();
        }
        int status = args.get(0).getInt();
        // WTERMSIG: status & 0x7f
        int signal = status & 0x7f;
        return new RuntimeScalar(signal).getList();
    }

    /**
     * WIFSTOPPED($status) - returns true if the child was stopped
     */
    public static RuntimeList wifstopped(RuntimeArray args, int ctx) {
        if (args.isEmpty()) {
            return new RuntimeScalar(0).getList();
        }
        int status = args.get(0).getInt();
        // WIFSTOPPED: (status & 0xff) == 0x7f
        boolean stopped = (status & 0xff) == 0x7f;
        return new RuntimeScalar(stopped ? 1 : 0).getList();
    }

    /**
     * WSTOPSIG($status) - returns the signal that stopped the child
     */
    public static RuntimeList wstopsig(RuntimeArray args, int ctx) {
        if (args.isEmpty()) {
            return new RuntimeScalar(0).getList();
        }
        int status = args.get(0).getInt();
        // WSTOPSIG: (status >> 8) & 0xff (same as WEXITSTATUS)
        int stopSig = (status >> 8) & 0xff;
        return new RuntimeScalar(stopSig).getList();
    }

    /**
     * WCOREDUMP($status) - returns true if a core dump was produced
     * Bit 7 of the status is the core dump flag
     */
    public static RuntimeList wcoredump(RuntimeArray args, int ctx) {
        if (args.isEmpty()) {
            return new RuntimeScalar(0).getList();
        }
        int status = args.get(0).getInt();
        // WCOREDUMP: (status & 0x80) != 0
        boolean coreDumped = (status & 0x80) != 0;
        return new RuntimeScalar(coreDumped ? 1 : 0).getList();
    }

    // Platform detection for signal/errno constants
    private static final boolean IS_MAC;
    private static final boolean IS_WINDOWS;
    static {
        String os = System.getProperty("os.name", "").toLowerCase();
        IS_MAC = os.contains("mac") || os.contains("darwin");
        IS_WINDOWS = os.contains("win");
    }

    // Signal constants (standard POSIX values for macOS/Linux; Windows has limited signals)
    public static RuntimeList const_SIGHUP(RuntimeArray a, int c) { return new RuntimeScalar(IS_WINDOWS ? 0 : 1).getList(); }
    public static RuntimeList const_SIGINT(RuntimeArray a, int c) { return new RuntimeScalar(2).getList(); }
    public static RuntimeList const_SIGQUIT(RuntimeArray a, int c) { return new RuntimeScalar(IS_WINDOWS ? 0 : 3).getList(); }
    public static RuntimeList const_SIGILL(RuntimeArray a, int c) { return new RuntimeScalar(4).getList(); }
    public static RuntimeList const_SIGTRAP(RuntimeArray a, int c) { return new RuntimeScalar(5).getList(); }
    public static RuntimeList const_SIGABRT(RuntimeArray a, int c) { return new RuntimeScalar(IS_WINDOWS ? 22 : 6).getList(); }
    public static RuntimeList const_SIGBUS(RuntimeArray a, int c) {
        return new RuntimeScalar(IS_WINDOWS ? 0 : IS_MAC ? 10 : 7).getList();
    }
    public static RuntimeList const_SIGFPE(RuntimeArray a, int c) { return new RuntimeScalar(8).getList(); }
    public static RuntimeList const_SIGKILL(RuntimeArray a, int c) { return new RuntimeScalar(9).getList(); }
    public static RuntimeList const_SIGUSR1(RuntimeArray a, int c) {
        return new RuntimeScalar(IS_WINDOWS ? 0 : IS_MAC ? 30 : 10).getList();
    }
    public static RuntimeList const_SIGSEGV(RuntimeArray a, int c) { return new RuntimeScalar(11).getList(); }
    public static RuntimeList const_SIGUSR2(RuntimeArray a, int c) {
        return new RuntimeScalar(IS_WINDOWS ? 0 : IS_MAC ? 31 : 12).getList();
    }
    public static RuntimeList const_SIGPIPE(RuntimeArray a, int c) { return new RuntimeScalar(IS_WINDOWS ? 0 : 13).getList(); }
    public static RuntimeList const_SIGALRM(RuntimeArray a, int c) { return new RuntimeScalar(IS_WINDOWS ? 0 : 14).getList(); }
    public static RuntimeList const_SIGTERM(RuntimeArray a, int c) { return new RuntimeScalar(15).getList(); }
    public static RuntimeList const_SIGCHLD(RuntimeArray a, int c) {
        return new RuntimeScalar(IS_WINDOWS ? 0 : IS_MAC ? 20 : 17).getList();
    }
    public static RuntimeList const_SIGCONT(RuntimeArray a, int c) {
        return new RuntimeScalar(IS_WINDOWS ? 0 : IS_MAC ? 19 : 18).getList();
    }
    public static RuntimeList const_SIGSTOP(RuntimeArray a, int c) {
        return new RuntimeScalar(IS_WINDOWS ? 0 : IS_MAC ? 17 : 19).getList();
    }
    public static RuntimeList const_SIGTSTP(RuntimeArray a, int c) {
        return new RuntimeScalar(IS_WINDOWS ? 0 : IS_MAC ? 18 : 20).getList();
    }

    // Errno constants (values 1-34 are the same on Linux and macOS; Windows MSVCRT matches for 1-34)
    public static RuntimeList const_EPERM(RuntimeArray a, int c) { return new RuntimeScalar(1).getList(); }
    public static RuntimeList const_ENOENT(RuntimeArray a, int c) { return new RuntimeScalar(2).getList(); }
    public static RuntimeList const_ESRCH(RuntimeArray a, int c) { return new RuntimeScalar(3).getList(); }
    public static RuntimeList const_EINTR(RuntimeArray a, int c) { return new RuntimeScalar(4).getList(); }
    public static RuntimeList const_EIO(RuntimeArray a, int c) { return new RuntimeScalar(5).getList(); }
    public static RuntimeList const_ENXIO(RuntimeArray a, int c) { return new RuntimeScalar(6).getList(); }
    public static RuntimeList const_E2BIG(RuntimeArray a, int c) { return new RuntimeScalar(7).getList(); }
    public static RuntimeList const_ENOEXEC(RuntimeArray a, int c) { return new RuntimeScalar(8).getList(); }
    public static RuntimeList const_EBADF(RuntimeArray a, int c) { return new RuntimeScalar(9).getList(); }
    public static RuntimeList const_ECHILD(RuntimeArray a, int c) { return new RuntimeScalar(10).getList(); }
    public static RuntimeList const_EAGAIN(RuntimeArray a, int c) {
        return new RuntimeScalar(IS_MAC ? 35 : 11).getList();
    }
    public static RuntimeList const_ENOMEM(RuntimeArray a, int c) { return new RuntimeScalar(12).getList(); }
    public static RuntimeList const_EACCES(RuntimeArray a, int c) { return new RuntimeScalar(13).getList(); }
    public static RuntimeList const_EFAULT(RuntimeArray a, int c) { return new RuntimeScalar(14).getList(); }
    public static RuntimeList const_ENOTBLK(RuntimeArray a, int c) { return new RuntimeScalar(IS_WINDOWS ? 0 : 15).getList(); }
    public static RuntimeList const_EBUSY(RuntimeArray a, int c) { return new RuntimeScalar(16).getList(); }
    public static RuntimeList const_EEXIST(RuntimeArray a, int c) { return new RuntimeScalar(17).getList(); }
    public static RuntimeList const_EXDEV(RuntimeArray a, int c) { return new RuntimeScalar(18).getList(); }
    public static RuntimeList const_ENODEV(RuntimeArray a, int c) { return new RuntimeScalar(19).getList(); }
    public static RuntimeList const_ENOTDIR(RuntimeArray a, int c) { return new RuntimeScalar(20).getList(); }
    public static RuntimeList const_EISDIR(RuntimeArray a, int c) { return new RuntimeScalar(21).getList(); }
    public static RuntimeList const_EINVAL(RuntimeArray a, int c) { return new RuntimeScalar(22).getList(); }
    public static RuntimeList const_ENFILE(RuntimeArray a, int c) { return new RuntimeScalar(23).getList(); }
    public static RuntimeList const_EMFILE(RuntimeArray a, int c) { return new RuntimeScalar(24).getList(); }
    public static RuntimeList const_ENOTTY(RuntimeArray a, int c) { return new RuntimeScalar(25).getList(); }
    public static RuntimeList const_ETXTBSY(RuntimeArray a, int c) { return new RuntimeScalar(IS_WINDOWS ? 0 : 26).getList(); }
    public static RuntimeList const_EFBIG(RuntimeArray a, int c) { return new RuntimeScalar(IS_WINDOWS ? 0 : 27).getList(); }
    public static RuntimeList const_ENOSPC(RuntimeArray a, int c) { return new RuntimeScalar(28).getList(); }
    public static RuntimeList const_ESPIPE(RuntimeArray a, int c) { return new RuntimeScalar(29).getList(); }
    public static RuntimeList const_EROFS(RuntimeArray a, int c) { return new RuntimeScalar(30).getList(); }
    public static RuntimeList const_EMLINK(RuntimeArray a, int c) { return new RuntimeScalar(31).getList(); }
    public static RuntimeList const_EPIPE(RuntimeArray a, int c) { return new RuntimeScalar(32).getList(); }
    public static RuntimeList const_EDOM(RuntimeArray a, int c) { return new RuntimeScalar(33).getList(); }
    public static RuntimeList const_ERANGE(RuntimeArray a, int c) { return new RuntimeScalar(34).getList(); }
    public static RuntimeList const_EWOULDBLOCK(RuntimeArray a, int c) {
        return new RuntimeScalar(IS_MAC ? 35 : 11).getList();
    }
    public static RuntimeList const_ECONNRESET(RuntimeArray a, int c) {
        return new RuntimeScalar(IS_WINDOWS ? 10054 : IS_MAC ? 54 : 104).getList();
    }
    public static RuntimeList const_EINPROGRESS(RuntimeArray a, int c) {
        return new RuntimeScalar(IS_WINDOWS ? 10036 : IS_MAC ? 36 : 115).getList();
    }

    /**
     * POSIX::uname() - returns (sysname, nodename, release, version, machine)
     */
    public static RuntimeList uname(RuntimeArray args, int ctx) {
        RuntimeList result = new RuntimeList();
        result.add(new RuntimeScalar(System.getProperty("os.name", "unknown")));
        try {
            result.add(new RuntimeScalar(java.net.InetAddress.getLocalHost().getHostName()));
        } catch (Exception e) {
            result.add(new RuntimeScalar("localhost"));
        }
        result.add(new RuntimeScalar(System.getProperty("os.version", "unknown")));
        result.add(new RuntimeScalar(System.getProperty("java.version", "unknown")));
        result.add(new RuntimeScalar(System.getProperty("os.arch", "unknown")));
        return result;
    }

    /**
     * POSIX::sigprocmask() - stub implementation
     * On JVM, signal mask manipulation is not directly supported.
     * Returns success (1) as a no-op.
     */
    public static RuntimeList sigprocmask(RuntimeArray args, int ctx) {
        return new RuntimeScalar(1).getList();
    }
}
