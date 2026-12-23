use strict;
use warnings;
use Test::More tests => 2;

{
    package Local::FalseEof;
    sub TIEHANDLE { bless {}, shift }
    sub EOF { '' }
}

{
    local *ARGV;
    @ARGV = ('pending');
    tie *ARGV, 'Local::FalseEof';
    is(eof(ARGV), '', 'explicit eof dispatches to tied ARGV');
    is(eof(), '', 'argumentless eof dispatches to tied ARGV');
}
