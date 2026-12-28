#!./perl -w
use strict;
use Config;
use Fcntl qw(O_CREAT O_RDWR);
use DB_File;
use Test::More;

{
    no warnings 'misc';
    my @plain = ('a');
    splice @plain, 8, 0;
}

my @cases = (
    ['past-end offset', 8, 0, 'splice() offset past end of array'],
    ['undefined offset and length', undef, undef,
        'Use of uninitialized value in splice', 'Use of uninitialized value in splice'],
);
for my $case (@cases) {
    my ($description, $offset, $length, @expected) = @$case;
    is_deeply(untied_warnings($offset, $length), \@expected, "plain $description warnings");
    is_deeply(recno_warnings($offset, $length), \@expected, "RECNO $description warnings");
}

sub untied_warnings {
    my ($offset, $length) = @_;
    my @plain = ('a');
    my @seen;
    eval {
        local $SIG{__WARN__} = sub { push @seen, shift };
        splice @plain, $offset, $length, 'x';
    };
    die $@ if length $@;
    s/ at .*//s, s/(uninitialized value) \$\w+/$1/ for @seen;
    return \@seen;
}

sub recno_warnings {
    my ($offset, $length) = @_;
    my @records;
    tie @records, 'DB_File', undef, O_CREAT | O_RDWR, 0600, $DB_RECNO or die $!;
    $records[0] = 'a';
    my @seen;
    eval {
        local $SIG{__WARN__} = sub { push @seen, shift };
        splice @records, $offset, $length, 'x';
    };
    die $@ if length $@;
    untie @records;
    s/ at .*//s for @seen;
    return \@seen;
}

done_testing();
