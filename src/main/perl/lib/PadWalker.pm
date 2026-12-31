package PadWalker;

use strict;
use warnings;
use Exporter 'import';

our $VERSION = '2.5';
our @EXPORT_OK = qw(peek_my peek_our closed_over peek_sub var_name set_closed_over);
our %EXPORT_TAGS = (all => \@EXPORT_OK);

# PerlOnJava records captured lexical containers on both compiled and
# interpreted closures, so the runtime can expose the live references that
# PadWalker callers expect.
sub peek_sub    { Internals::jperl_peek_sub(@_) }

sub _ordered_pad_names {
    my ($pad) = @_;
    # Slot zero is reserved for the argument array. Both PadWalker and B use
    # the same slot order so numeric capture keys can address the CV pad.
    return (undef, sort keys %$pad);
}

sub closed_over {
    my $captured = Internals::jperl_closed_over(@_);
    return $captured unless wantarray;

    my @names = _ordered_pad_names(peek_sub(@_));
    my %indexed;
    for my $index (1 .. $#names) {
        my $name = $names[$index];
        $indexed{$index} = $captured->{$name} if exists $captured->{$name};
    }
    return ($captured, \%indexed);
}

sub _unsupported {
    die "PadWalker::$_[0] is not implemented on PerlOnJava\n";
}

sub peek_my         { Internals::jperl_peek_my(@_) }
sub peek_our        { Internals::jperl_peek_our(@_) }
sub var_name        { Internals::jperl_var_name(@_) }
sub set_closed_over { Internals::jperl_set_closed_over(@_) }

1;
