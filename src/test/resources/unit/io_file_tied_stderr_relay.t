use strict;
use warnings;
use IO::File;
use File::Temp qw(tempfile);
use Tie::Handle;
use Test::More tests => 3;

my ($original, $path) = tempfile(UNLINK => 1);
close $original or die "close: $!";
my $errhandle;
sub write_error {
    print $errhandle @_ if $errhandle;
}

{
    package LocalRelay;
    use parent 'Tie::StdHandle';
    sub WRITE {
        my $relay = shift;
        main::write_error($_[0]);
        $relay->Tie::StdHandle::WRITE(@_);
    }
}
$errhandle = IO::File->new($path, '>') or die "IO::File: $!";
$errhandle->autoflush;
tie *STDERR, 'LocalRelay', '>&STDERR' or die "tie: $!";
my $relay_class = ref(tied *STDERR);
my $ok = eval { warn "relayed warning\n"; 1 };
my $failure = $@;
untie *STDERR;
is($relay_class, 'LocalRelay', 'opening the relay preserves its blessing');
ok($ok, 'warning can be printed through the relay') or diag($failure);
close $errhandle or die "close: $!";
open my $read, '<', $path or die "read: $!";
is(scalar <$read>, "relayed warning\n", 'IO::File receives the warning');
