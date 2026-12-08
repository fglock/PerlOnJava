use strict;
use warnings;
use Test::More tests => 1;

our @result;
BEGIN {
    require re;
    re->import('/x');
    eval q{
        push @result, ('a b' =~ /a b/ ? 'ok' : 'nokay');
        use re '/m';
        push @result, ('a b' =~ /a b/ ? 'ok' : 'nokay');
    };
}
push @result, ('ab' =~ /a b/ ? 'ok' : 'nokay');

is_deeply(\@result, [qw(ok ok ok)], 'string eval restores the outer regex hints');
