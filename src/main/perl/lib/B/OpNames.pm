package B::OpNames;

use strict;
use warnings;

# Opcode names in Perl v5.44.0 PL_op_name order, from opcode.h.
# Distributed under the same terms as Perl itself.
our @NAMES = qw(
    null stub scalar pushmark wantarray const gvsv gv gelem padsv
    padsv_store padav padhv padany rv2gv rv2sv av2arylen rv2cv anoncode
    prototype refgen srefgen ref bless backtick glob readline rcatline
    regcmaybe regcreset regcomp match qr subst substcont trans transr
    sassign aassign chop schop chomp schomp defined undef study pos preinc
    i_preinc predec i_predec postinc i_postinc postdec i_postdec pow
    multiply i_multiply divide i_divide modulo i_modulo repeat add i_add
    subtract i_subtract concat multiconcat stringify left_shift right_shift
    lt i_lt gt i_gt le i_le ge i_ge eq i_eq ne i_ne ncmp i_ncmp slt sgt sle
    sge seq sne scmp bit_and bit_xor bit_or nbit_and nbit_xor nbit_or
    sbit_and sbit_xor sbit_or negate i_negate not complement ncomplement
    scomplement smartmatch atan2 sin cos rand srand exp log sqrt int hex oct
    abs length substr substr_left vec index rindex sprintf formline ord chr
    crypt ucfirst lcfirst uc lc quotemeta rv2av aelemfast aelemfast_lex
    aelemfastlex_store aelem aslice kvaslice aeach avalues akeys each values
    keys delete exists rv2hv helem hslice kvhslice multideref unpack pack
    split join list lslice anonlist anonhash emptyavhv splice push pop shift
    unshift sort reverse grepstart grepwhile anystart allstart anywhile
    mapstart mapwhile range flip flop and or xor dor cond_expr andassign
    orassign dorassign entersub leavesub leavesublv argcheck argelem
    argdefelem caller warn die reset lineseq nextstate dbstate unstack enter
    leave scope enteriter iter enterloop leaveloop return last next redo
    dump goto exit method method_named method_super method_redir
    method_redir_super entergiven leavegiven enterwhen leavewhen break
    continue open close pipe_op fileno umask binmode tie untie tied dbmopen
    dbmclose sselect select getc read enterwrite leavewrite prtf print say
    sysopen sysseek sysread syswrite eof tell seek truncate fcntl ioctl
    flock send recv socket sockpair bind connect listen accept shutdown
    gsockopt ssockopt getsockname getpeername lstat stat ftrread ftrwrite
    ftrexec fteread ftewrite fteexec ftis ftsize ftmtime ftatime ftctime
    ftrowned fteowned ftzero ftsock ftchr ftblk ftfile ftdir ftpipe ftsuid
    ftsgid ftsvtx ftlink fttty fttext ftbinary chdir chown chroot unlink
    chmod utime rename link symlink readlink mkdir rmdir open_dir readdir
    telldir seekdir rewinddir closedir fork wait waitpid system exec kill
    getppid getpgrp setpgrp getpriority setpriority time tms localtime
    gmtime alarm sleep shmget shmctl shmread shmwrite msgget msgctl msgsnd
    msgrcv semop semget semctl require dofile hintseval entereval leaveeval
    entertry leavetry ghbyname ghbyaddr ghostent gnbyname gnbyaddr gnetent
    gpbyname gpbynumber gprotoent gsbyname gsbyport gservent shostent
    snetent sprotoent sservent ehostent enetent eprotoent eservent gpwnam
    gpwuid gpwent spwent epwent ggrnam ggrgid ggrent sgrent egrent getlogin
    syscall lock once custom coreargs avhvswitch runcv fc padcv introcv
    clonecv padrange refassign lvref lvrefslice lvavref anonconst isa
    cmpchain_and cmpchain_dup entertrycatch leavetrycatch poptry catch
    pushdefer is_bool is_weak weaken unweaken blessed refaddr reftype ceil
    floor is_tainted helemexistsor methstart initfield classname multiparam
    paramtest paramstore
);
our %TYPES = map { $NAMES[$_] => $_ } 0 .. $#NAMES;

1;
