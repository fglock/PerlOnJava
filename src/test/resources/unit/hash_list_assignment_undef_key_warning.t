use strict;
use warnings;
use Test::More tests => 3;

my @warnings;
local $SIG{__WARN__} = sub { push @warnings, @_ };

sub assign_conditions {
    my %conditions;
    %conditions = @_;
    return \%conditions;
}

sub register_providers {
    my %providers;
    %providers = @_;
    return \%providers;
}

my $undefined;
assign_conditions($undefined, 'watch');
register_providers($undefined, 'register');

is(scalar @warnings, 2, 'hash list assignments warn for each undefined key');
like($warnings[0], qr/Use of uninitialized value(?: .*?)? in list assignment/,
    'watch/select style assignment uses Perl list-assignment warning');
like($warnings[1], qr/Use of uninitialized value(?: .*?)? in list assignment/,
    'register style assignment uses Perl list-assignment warning');
