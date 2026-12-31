use strict;
use warnings;
use Test::More;
use File::Temp 'tempdir';

BEGIN {
    if (!eval { require UUID; 1 }) {
        die $@ if $^X =~ m{(?:^|[\\/])jperl(?:\.bat|-exec)?\z};
        plan skip_all => 'UUID 0.39 or later is required on standard Perl';
    }
    eval { require threads; 1 } or plan skip_all => 'Perl threads are unavailable';
    UUID->import(qw(uuid1 uuid6));
}

my $dir = tempdir(CLEANUP => 1);
my $path = "$dir/shared.txt";
UUID::_persist($path);
UUID::_defer(0);
uuid1();

my $child = threads->create(sub {
    my $next = "$dir/other.txt";
    UUID::_persist($next);
    UUID::_defer(1);
    UUID->import(':mac=unique');
    return $next;
});
my $next = $child->join;
is(UUID::_persist(), $next, 'persistence control is shared with ithreads');
is(UUID::_defer(), 1, 'deferral control is shared with ithreads');
isnt(substr(uuid1(), 24), substr(uuid6(), 24), 'node mode is shared with ithreads');
UUID::_defer(0);
uuid6();
ok(-f $next, 'new shared path is used by parent generation');
UUID::_persist(undef);
done_testing;
