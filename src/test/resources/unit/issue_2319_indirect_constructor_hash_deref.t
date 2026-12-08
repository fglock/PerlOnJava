use strict;
use warnings;
use Test::More;

{
    package Probe::TLS;
    sub new {
        my ($class, %context) = @_;
        return "$class:$context{marker}";
    }
}

sub new { die "wrong constructor dispatch\n" }

my $context = { marker => 'right' };
my $constructed = new Probe::TLS %$context;
is($constructed, 'Probe::TLS:right',
    'indirect constructor receives the hash dereference arguments');

done_testing;
