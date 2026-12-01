package autovivification;

use strict;
use warnings;

our $VERSION = '0.18';

my %bits = (
    strict => A_HINT_STRICT,
    warn   => A_HINT_WARN,
    fetch  => A_HINT_FETCH | A_HINT_KEYS | A_HINT_VALUES,
    store  => A_HINT_STORE,
    exists => A_HINT_EXISTS,
    delete => A_HINT_DELETE,
);

sub unimport {
    shift;
    my $hint = _detag($^H{+(__PACKAGE__)}) || 0;
    @_ = qw<fetch exists delete> unless @_;
    $hint |= $bits{$_} for grep exists $bits{$_}, @_;
    $^H |= 0x00020000;
    $^H{+(__PACKAGE__)} = _tag($hint);
    ();
}

sub import {
    shift;
    my $hint = 0;
    if (@_) {
        $hint = _detag($^H{+(__PACKAGE__)}) || 0;
        $hint &= ~$bits{$_} for grep exists $bits{$_}, @_;
    }
    $^H |= 0x00020000;
    $^H{+(__PACKAGE__)} = _tag($hint);
    ();
}

1;
