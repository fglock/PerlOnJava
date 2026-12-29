package Config;

#
# Config.pm - PerlOnJava configuration module
#
# This module provides access to configuration values for the PerlOnJava runtime.
# It is designed to be compatible with Perl's Config module but provides
# values specific to the Java environment.
#
# Author: Flavio S. Glock
#

use strict;
use warnings;
use Java::System qw(getProperty getenv);

our ( %Config, $VERSION );

$VERSION = "5.044002";

# Skip @Config::EXPORT because it only contains %Config, which we special
# case below as it's not a function. @Config::EXPORT won't change in the
# lifetime of Perl 5.
my %Export_Cache = (myconfig => 1, config_sh => 1, config_vars => 1,
    config_re => 1, compile_date => 1, local_patches => 1,
    bincompat_options => 1, non_bincompat_options => 1,
    header_files => 1);

@Config::EXPORT = qw(%Config);
@Config::EXPORT_OK = keys %Export_Cache;

# Define our own import method to avoid pulling in the full Exporter:
sub import {
    shift;
    @_ = @Config::EXPORT unless @_;

    my @funcs = grep $_ ne '%Config', @_;
    my $export_Config = @funcs < @_ ? 1 : 0;

    no strict 'refs';
    my $callpkg = caller(0);
    foreach my $func (@funcs) {
        die qq{"$func" is not exported by the Config module\n}
            unless $Export_Cache{$func};
        *{$callpkg.'::'.$func} = \&{$func};
    }

    *{"$callpkg\::Config"} = \%Config if $export_Config;
    return;
}

die "$0: Perl lib version (5.44.2) doesn't match executable '$^X' version ($])"
    unless $^V;

$^V eq 5.44.2
    or die sprintf "%s: Perl lib version (5.44.2) doesn't match executable '$^X' version (%vd)", $0, $^V;


# Get Java system properties using Java::System module
my $java_version = getProperty('java.version') || '21';
my $java_vendor = getProperty('java.vendor') || 'Unknown';
my $os_name = getProperty('os.name') || 'Java';
my $os_arch = getProperty('os.arch') || 'jvm';
my $os_version = getProperty('os.version') || 'unknown';
my $file_separator = getProperty('file.separator') || '/';
my $path_separator = getProperty('path.separator') || ':';
my $user_home = getProperty('user.home') || '';
my $user_dir = getProperty('user.dir') || '';
my $java_home = getProperty('java.home') || '';
my $user_name = getProperty('user.name') || 'unknown';
my $perlonjava_override = getenv('PERLONJAVA_HOME');
my $perlonjava_home = defined($perlonjava_override) && length($perlonjava_override)
    ? $perlonjava_override
    : ($user_home
    ? _catdir($file_separator, $user_home, '.perlonjava')
    : '.perlonjava');
my $core_privlib = _catdir($file_separator, $perlonjava_home, 'core', 'lib', 'perl5', '5.44.2');
my $core_archlib = _catdir($file_separator, $core_privlib, "java-$java_version-$os_arch");
_ensure_dir(_catdir($file_separator, $core_archlib, 'CORE'));
_ensure_core_probe_file(
    _catdir($file_separator, $core_privlib, 'strict.pm'),
    "# PerlOnJava core-library probe marker.\n# The real strict.pm is loaded from jar-resource:/PERL5LIB.\n1;\n",
);
_ensure_core_probe_file(
    _catdir($file_separator, $core_privlib, 'File', 'Find.pm'),
    "# PerlOnJava core-library probe marker.\n# The real File::Find is loaded from jar-resource:/PERL5LIB.\n1;\n",
);
my @core_keywords = split ' ', <<'END_CORE_KEYWORDS';
NULL __FILE__ __LINE__ __PACKAGE__ __CLASS__ __DATA__ __END__ __SUB__ ADJUST AUTOLOAD
BEGIN UNITCHECK DESTROY END INIT CHECK abs accept alarm all and any atan2 bind binmode
bless break caller catch chdir chmod chomp chop chown chr chroot class close closedir
cmp connect continue cos crypt dbmclose dbmopen default defer defined delete die do
dump each else elsif endgrent endhostent endnetent endprotoent endpwent endservent eof
eq eval evalbytes exec exists exit exp fc fcntl field fileno finally flock for foreach
fork format formline ge getc getgrent getgrgid getgrnam gethostbyaddr gethostbyname
gethostent getlogin getnetbyaddr getnetbyname getnetent getpeername getpgrp getppid
getpriority getprotobyname getprotobynumber getprotoent getpwent getpwnam getpwuid
getservbyname getservbyport getservent getsockname getsockopt given glob gmtime goto
grep gt hex if index int ioctl isa join keys kill last lc lcfirst le length link listen
local localtime lock log lstat lt m map method mkdir msgctl msgget msgrcv msgsnd my ne
next no not oct open opendir or ord our pack package pipe pop pos print printf
prototype push q qq qr quotemeta qw qx rand read readdir readline readlink readpipe
recv redo ref rename require reset return reverse rewinddir rindex rmdir s say scalar
seek seekdir select semctl semget semop send setgrent sethostent setnetent setpgrp
setpriority setprotoent setpwent setservent setsockopt shift shmctl shmget shmread
shmwrite shutdown sin sleep socket socketpair sort splice split sprintf sqrt srand stat
state study sub substr symlink syscall sysopen sysread sysseek system syswrite tell
telldir tie tied time times tr try truncate uc ucfirst umask undef unless unlink unpack
unshift untie until use utime values vec wait waitpid wantarray warn when while write x
xor y
END_CORE_KEYWORDS
my $keyword_number = 0;
my $keywords_header = join '', map {
    sprintf "#define KEY_%s\t\t%d\n", $_, $keyword_number++
} @core_keywords;
_ensure_core_probe_file(
    _catdir($file_separator, $core_archlib, 'CORE', 'keywords.h'),
    $keywords_header,
) if length $keywords_header;

sub _perl_os_name {
    my ($name) = @_;
    my $lc = lc($name || 'unknown');
    return 'MSWin32' if $lc =~ /^win/;
    return 'darwin'  if $lc =~ /^(?:mac|darwin)/;
    return 'linux'   if $lc =~ /(?:nix|nux|linux)/;
    return 'solaris' if $lc =~ /(?:sunos|solaris)/;
    return 'aix'     if $lc =~ /aix/;
    return 'freebsd' if $lc =~ /freebsd/;
    return 'openbsd' if $lc =~ /openbsd/;
    $lc =~ s/\s+//g;
    return $lc;
}

sub _perl_launcher_suffix {
    my ($is_windows, $perl_path) = @_;
    return '' unless $is_windows;
    return lc $1 if defined($perl_path) && $perl_path =~ /(\.(?:bat|cmd|exe))\z/i;
    return '.bat';
}

# Best-effort hostname; falls back to "localhost" if Java doesn't expose it.
my $host_name = eval {
    require Sys::Hostname;
    Sys::Hostname::hostname();
} || 'localhost';

# Detect the real system C compiler by walking PATH directly.
# This is needed so that Makefile.PL files which run "$Config{cc} -o ..."
# to test for C library availability (e.g. Gzip::Faster checks for zlib)
# actually invoke a working C compiler instead of javac.
#
# We deliberately avoid backticks / system() here: spawning a subprocess
# (e.g. `which cc`) is slow, sets $?, and is not portable (Windows has no
# 'which').  Walking $ENV{PATH} in pure Perl is fast, leaves $? untouched,
# and works on every platform.
my $system_cc = do {
    my $is_win = lc($os_name) =~ /win/;
    my @candidates = $is_win ? qw(cl cc gcc) : qw(cc gcc clang);
    my $sep        = $is_win ? ';' : ':';
    my @path_dirs  = split /\Q$sep\E/, ($ENV{PATH} // '');
    my $found      = '';
    SEARCH: for my $candidate (@candidates) {
        for my $dir (@path_dirs) {
            # On Windows executables may have a .exe suffix
            for my $suffix ($is_win ? ('', '.exe', '.cmd') : ('')) {
                if (-x "$dir/$candidate$suffix") {
                    $found = $candidate;
                    last SEARCH;
                }
            }
        }
    }
    $found || ($is_win ? 'cl' : 'cc');
};

# Normalize OS name to Perl's $^O conventions.
$os_name = _perl_os_name($os_name);
my $is_windows = $os_name eq 'MSWin32';
my $perl_launcher_suffix = _perl_launcher_suffix($is_windows, $^X);
# Config's signal size must match both of its signal tables.
my ($sig_name, $sig_num);
if ($is_windows) {
    $sig_name = 'ZERO INT ILL FPE SEGV TERM ABRT BREAK';
    $sig_num = '0 2 4 8 11 15 22 21';
} elsif ($os_name eq 'darwin') {
    $sig_name = 'ZERO HUP INT QUIT ILL TRAP ABRT EMT FPE KILL BUS SEGV SYS PIPE ALRM TERM URG STOP TSTP CONT CHLD TTIN TTOU IO XCPU XFSZ VTALRM PROF WINCH INFO USR1 USR2 IOT';
    $sig_num = '0 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15 16 17 18 19 20 21 22 23 24 25 26 27 28 29 30 31 6';
} else {
    $sig_name = 'ZERO HUP INT QUIT ILL TRAP ABRT BUS FPE KILL USR1 SEGV USR2 PIPE ALRM TERM';
    $sig_num = '0 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15';
}
my $startperl = '#!' . $^X;

sub TIEHASH  { bless $_[1], $_[0] }
sub FETCH    { $_[0]->{$_[1]} }
sub EXISTS   { exists $_[0]->{$_[1]} }
sub FIRSTKEY { my $count = keys %{$_[0]}; each %{$_[0]} }
sub NEXTKEY  { each %{$_[0]} }
sub SCALAR   { scalar %{$_[0]} }

# CPAN's configure fallback updates feature flags through the public hash.
sub STORE    { $_[0]->{$_[1]} = $_[2] }
sub DELETE   { delete $_[0]->{$_[1]} }
sub CLEAR    { %{$_[0]} = () }

tie %Config, 'Config', {
    archname => "java-$java_version-$os_arch",
    myarchname => "$os_arch-$os_name",
    myuname => "$os_name $os_version $os_arch",
    osname => $os_name,
    osvers => $os_version,

    # Keep the historical Config fields used by Perl's -v diagnostic aligned
    # with $^V and PerlOnJava's advertised compatibility version.
    PERL_REVISION => 5,
    PERL_VERSION => 44,
    PERL_SUBVERSION => 2,
    d_fchdir => 'define',
    d_fchmod => 'define',
    # Open path-backed CustomFileChannel handles support chown; anonymous
    # descriptors still report fchown as unimplemented.
    d_fchown => 'define',

    # User::pwent uses these Configure probes to expose only fields supported
    # by the active passwd structure. PerlOnJava's FFM adapter provides the
    # portable passwd fields and does not expose platform-specific extensions.
    d_pwage => undef,
    d_pwchange => undef,
    d_pwclass => undef,
    d_pwcomment => undef,
    d_pwexpire => undef,
    d_pwgecos => 'define',
    d_pwpasswd => 'define',
    d_pwquota => undef,

    # PerlOnJava specific
    perlonjava => '5.44.2',
    java_version => $java_version,
    java_vendor => $java_vendor,
    java_home => $java_home,

    # Compiler settings
    # cc/ld report the *system* C compiler so that Makefile.PL probes
    # (e.g. in Gzip::Faster) that test C compilation with "$Config{cc} -o ..."
    # actually invoke a real C compiler rather than javac.  PerlOnJava's
    # MakeMaker (MM_PerlOnJava) still skips all XS/C build steps, so setting
    # these to the real compiler does not accidentally enable native builds.
    cc => $system_cc,
    ld => $system_cc,
    ccflags => '',
    ldflags => '',
    lddlflags => '',
    optimize => '',

    # Library/path configuration
    path_sep => $path_separator,
    file_sep => $file_separator,
    more => 'more',

    # User directories
    home => $user_home,
    pwd => $user_dir,

    # Build / maintainer identity. Real perl populates these at Configure
    # time. Under PerlOnJava there is no Configure, so we synthesise sane
    # defaults from the running JVM. They show up in Pod::Html output
    # (<link rev="made" href="mailto:...">), in test fixtures that
    # interpolate $Config{perladmin}, and in the like.
    perladmin => "$user_name\@$host_name",
    cf_email  => "$user_name\@$host_name",
    cf_by     => $user_name,
    myhostname => $host_name,

    # Standard Perl paths. The core exp paths must be real directories because
    # CPAN build helpers such as ExtUtils::CBuilder probe $archlibexp/CORE.
    archlib => $core_archlib,
    archlibexp => $core_archlib,
    privlibexp => $core_privlib,
    sitearchexp => 'perlonjava/lib/perl5/site_perl/5.44.2/' . "java-$java_version-$os_arch",
    sitelibexp => 'perlonjava/lib/perl5/site_perl/5.44.2',
    vendorarchexp => 'perlonjava/lib/perl5/vendor_perl/5.44.2/' . "java-$java_version-$os_arch",
    vendorlibexp => 'perlonjava/lib/perl5/vendor_perl/5.44.2',

    # Script directory (JAR-embedded scripts at /bin/)
    scriptdir => 'jar:PERL5BIN',
    scriptdirexp => 'jar:PERL5BIN',

    # Dynamic loading (Java uses classloading)
    dlext => 'jar',
    dlsrc => 'classloader',
    so => 'jar',

    # File locking (supported via Java's FileLock API)
    d_flock => 'define',
    d_fcntl_can_lock => 'define',

    # Interpreter threading and multiplicity are provided by isolated
    # PerlRuntime instances backed by JVM threads.
    useithreads => 'define',
    usethreads => 'define',
    usemultiplicity => 'define',

    # Sizes (Java platform - 64-bit integer model)
    shortsize => '2',
    intsize => '4',
    longsize => '8',
    ptrsize => '8',
    doublesize => '8',
    longdblsize => '8',
    nvsize => '8',
    uvsize => '8',
    sizesize => '8',
    byteorder => _determine_byteorder(),

    ivsize => 8,
    lseeksize => 8,

    # Type names (matching a 64-bit Perl on LP64 platforms)
    ivtype => 'long',
    uvtype => 'unsigned long',
    nvtype => 'double',
    i8type => 'signed char',
    u8type => 'unsigned char',
    i16type => 'short',
    u16type => 'unsigned short',
    i32type => 'int',
    u32type => 'unsigned int',
    i64type => 'long',
    u64type => 'unsigned long',

    # 64-bit integer support
    use64bitint => 'define',
    d_quad => 'define',
    d_longlong => 'define',
    longlongsize => 8,
    quadtype => 'long',
    uquadtype => 'unsigned long',
    
    # nv_preserves_uv_bits: Number of bits in an unsigned integer that can be
    # preserved in a floating-point number (NV) without loss of precision.
    # IEEE-754 doubles preserve every integer through 53 bits.
    nv_preserves_uv_bits => 53,
    
    # A double cannot preserve every 64-bit UV value.
    d_nv_preserves_uv => undef,

    # Features available in PerlOnJava
    d_readlink => 'define',
    d_symlink => _check_symlink_support(),
    d_fork => undef,  # No true fork in Java
    # PerlOnJava provides neither a real fork nor Perl's interpreter-level
    # pseudo-fork emulation.  Advertising either capability causes callers
    # to run process-isolation tests against an operation that always fails.
    d_pseudofork => undef,
    # Filehandle variants are supported using the path captured when Perl
    # opens the handle. This preserves the runtime's path-based handle model.
    d_fchmod => 'define',
    d_fchdir => 'define',
    d_alarm => 'define', # We now have alarm support with signal queue
    d_chown => _check_chown_support(),
    d_chroot => undef,
    d_crypt => 'define',
    d_double_has_inf => 'define',
    d_double_has_nan => 'define',
    d_double_style_ieee => 'define',

    # Directory handles — we implement opendir/readdir/telldir/closedir
    # via java.nio. Devel::Symdump (and similar introspection modules)
    # branch on these to choose between telldir() and B::IO::IoTYPE
    # introspection, so they need to be advertised honestly.
    d_telldir   => 'define',
    d_seekdir   => 'define',
    d_rewinddir => 'define',
    d_readdir   => 'define',
    
    # Socket support - we have implemented socket operators
    d_socket => 'define',
    d_getpbyname => 'define',
    d_gethbyname => 'define',
    d_sockpair => undef,  # Not implemented yet
    d_oldsock => undef,
    
    # Network functions
    d_gethostbyname => 'define',
    d_getprotobyname => 'define',
    d_getservbyname => 'define',

    # Signal handling - signal 0 is ZERO (used for process existence checks).
    # Keep the platform's names and numbers paired; derive the size from them.
    sig_name => $sig_name,
    sig_num => $sig_num,
    sig_size => scalar(split ' ', $sig_name),

    # Executable
    obj_ext => '.o',
    exe_ext => $is_windows ? '.exe' : '',
    _exe => $perl_launcher_suffix,
    perlpath => $^X,  # Path to the perl interpreter (jperl)
    startperl => $startperl,  # Shebang line for Perl scripts
    sharpbang => '#!',  # Shebang prefix
    eunicefix => ':',   # No-op fixer (only used on EUNICE)

    # Version info
    version => '5.44.2',
    version_patchlevel_string => 'version 44 patchlevel 2',
    api_version => '44',
    api_subversion => '2',
    api_versionstring => '5.44.2',

    # Build configuration
    dont_use_nlink => undef,
    usevendorprefix => undef,
    usesitecustomize => 'define',

    # Include paths (empty for Java)
    inc_version_list => '',

    # Library paths (Java classpath)
    libpth => '',
    ldlibpthname => 'CLASSPATH',

    # Make/build tools
    make => 'make',
    gmake => 'gmake',

    # Install prefixes
    prefix => '/usr/local',
    prefixexp => '/usr/local',
    installprefix => '/usr/local',
    installprefixexp => '/usr/local',
    
    # Site installation paths (for user-installed modules via jcpan)
    siteprefix => $perlonjava_home,
    siteprefixexp => $perlonjava_home,
    installsitelib => _catdir($file_separator, $perlonjava_home, 'lib'),
    installsitearch => _catdir($file_separator, $perlonjava_home, 'lib'),
    installsitebin => _catdir($file_separator, $perlonjava_home, 'bin'),
    installsitescript => _catdir($file_separator, $perlonjava_home, 'bin'),
    installsiteman1dir => _catdir($file_separator, $perlonjava_home, 'man', 'man1'),
    installsiteman3dir => _catdir($file_separator, $perlonjava_home, 'man', 'man3'),
    
    # Core installation paths (read-only, in JAR)
    installprivlib => 'jar-resource:/PERL5LIB',
    installarchlib => 'jar-resource:/PERL5LIB',
    installbin => 'jar:PERL5BIN',
    installscript => 'jar:PERL5BIN',
    installman1dir => _catdir($file_separator, $perlonjava_home, 'man', 'man1'),
    installman3dir => _catdir($file_separator, $perlonjava_home, 'man', 'man3'),

    # Man page directories
    man1dir => _catdir($file_separator, $perlonjava_home, 'man', 'man1'),
    man3dir => _catdir($file_separator, $perlonjava_home, 'man', 'man3'),
    man1direxp => _catdir($file_separator, $perlonjava_home, 'man', 'man1'),
    man3direxp => _catdir($file_separator, $perlonjava_home, 'man', 'man3'),
    siteman1dir => _catdir($file_separator, $perlonjava_home, 'man', 'man1'),
    siteman3dir => _catdir($file_separator, $perlonjava_home, 'man', 'man3'),
    siteman1direxp => _catdir($file_separator, $perlonjava_home, 'man', 'man1'),
    siteman3direxp => _catdir($file_separator, $perlonjava_home, 'man', 'man3'),

    # Man page section suffixes
    man1ext => '1',
    man3ext => '3pm',

    # Perl tests use this
    useperlio => 'define',
    
    # Extensions available in PerlOnJava
    extensions => 'Fcntl IO File/Glob Socket IO::Socket',
    dynamic_ext => 'Fcntl IO File/Glob Socket IO::Socket',
    static_ext => '',
    
    # File operations
    d_truncate => 'define',  # We have truncate support
    d_ftruncate => 'define',
};

sub non_bincompat_options() {}
sub bincompat_options() {}

# Perl 5.44's Config API exposes this probe for code that must avoid behaviour
# which panics only in a C-level DEBUGGING build.  PerlOnJava has no such C
# build mode, so it is always false.
sub DEBUGGING () { 0 }

sub _catdir {
    my ($sep, @parts) = @_;
    my $path = shift @parts;
    for my $part (@parts) {
        next unless defined $part && length $part;
        $path =~ s/\Q$sep\E+\z//;
        $path .= $sep . $part;
    }
    return $path;
}

sub _ensure_dir {
    my ($dir) = @_;
    return if -d $dir;

    my $sep = $file_separator;
    my @parts = grep length, split /\Q$sep\E+/, $dir;
    my $current = $dir =~ /^\Q$sep\E/ ? $sep : '';

    for my $part (@parts) {
        $current = length($current) && $current ne $sep
            ? _catdir($sep, $current, $part)
            : $current . $part;
        mkdir $current unless -d $current;
    }
}

sub _ensure_core_probe_file {
    my ($path, $content) = @_;
    return if -f $path;

    my @parts = split /\Q$file_separator\E/, $path;
    pop @parts;
    my $dir = join $file_separator, @parts;
    _ensure_dir($dir) if length $dir;

    if (open my $fh, '>', $path) {
        print {$fh} $content;
        close $fh;
    }
}

# Return a string describing the perl configuration (like perl -V)
sub myconfig {
    my $config = "Summary of my perl5 (revision 5 version 44 subversion 2) configuration:\n";
    $config .= "   \n";  # Blank line with leading spaces (matches Perl format)
    $config .= "  Platform:\n";
    $config .= "    osname=$Config{osname}\n";
    $config .= "    osvers=$Config{osvers}\n";
    $config .= "    archname=$Config{archname}\n";
    $config .= "  Compiler:\n";
    $config .= "    cc=$Config{cc}\n";
    $config .= "  Linker and Libraries:\n";
    $config .= "    ld=$Config{ld}\n";
    $config .= "    so=$Config{so}\n";
    $config .= "  Dynamic Linking:\n";
    $config .= "    dlext=$Config{dlext}\n";
    $config .= "\n\n";  # Trailing newlines to match Perl format
    return $config;
}

# Helper functions
sub _determine_byteorder {
    my $test = pack("Q", 0x0102030405060708);
    my @bytes = unpack("C8", $test);
    if ($bytes[0] == 0x08) {
        return "12345678";
    } elsif ($bytes[0] == 0x01) {
        return "87654321";
    } else {
        return "unknown";
    }
}

sub _check_symlink_support {
    # Check if the OS supports symbolic links
    my $os = lc(getProperty('os.name') || '');
    return undef if $os =~ /win/;
    return 'define';
}

sub _check_chown_support {
    # Check if the OS supports chown
    my $os = lc(getProperty('os.name') || '');
    return undef if $os =~ /win/;
    return 'define';
}

1;
