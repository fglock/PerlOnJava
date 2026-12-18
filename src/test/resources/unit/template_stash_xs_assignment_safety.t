use strict;
use warnings;
use Test::More;
use FindBin qw($Bin);
use File::Spec;

BEGIN {
    package Template::Stash;
    our $PRIVATE = qr/^[_.]/;
    our $VERSION = 3.105;
    sub new { bless {}, shift }
    sub _qualified { defined $_[0] && $_[0] =~ /[:']/ }
    $INC{'Template/Stash.pm'} = __FILE__;
}

require File::Spec->rel2abs(File::Spec->catfile(
    $Bin, qw(.. .. .. .. src main perl lib Template Stash XS.pm)
));

{
    package Local::FickleKey;
    use overload '""' => sub {
        $_[0]->{reads}++;
        return $_[0]->{reads} == 1 ? 'public' : '_secret';
    }, fallback => 1;
}

{
    package Local::UnsafeMethod;
    our $calls = 0;
    sub secret { $calls++; return 'secret' }
}

my $stash = Template::Stash::XS->new();
my $values = { public => 'old', _secret => 'private' };
my $key = bless { reads => 0 }, 'Local::FickleKey';
$stash->_assign($values, $key, [], 'changed', 0);
is($key->{reads}, 1, 'overloaded key is stringified once');
is($values->{public}, 'changed', 'assignment uses the checked key text');
is($values->{_secret}, 'private', 'private key remains untouched');

my $object = bless {}, 'Local::UnsafeMethod';
my $ok = eval {
    $stash->_assign($object, 'Local::UnsafeMethod::secret', [], 1, 0);
    1;
};
ok(!$ok, 'qualified method assignment is rejected');
is($Local::UnsafeMethod::calls, 0, 'qualified method was not invoked');

done_testing();
