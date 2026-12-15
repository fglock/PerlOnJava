package File::Glob;

use strict;
use warnings;

our $VERSION = '1.39';

use Exporter 'import';

our @EXPORT_OK = qw(
    glob
    bsd_glob
    csh_glob
    GLOB_ERROR
    GLOB_CSH
    GLOB_NOMAGIC
    GLOB_QUOTE
    GLOB_TILDE
    GLOB_BRACE
    GLOB_NOCHECK
    GLOB_NOSORT
    GLOB_NOSPACE
    GLOB_ABEND
    GLOB_ALPHASORT
    GLOB_ALTDIRFUNC
);

our %EXPORT_TAGS = (
    'bsd_glob' => [ qw(
        bsd_glob
        GLOB_ERROR
        GLOB_CSH
        GLOB_NOMAGIC
        GLOB_QUOTE
        GLOB_TILDE
        GLOB_BRACE
        GLOB_NOCHECK
        GLOB_NOSORT
        GLOB_NOSPACE
        GLOB_ABEND
        GLOB_ALPHASORT
        GLOB_ALTDIRFUNC
    ) ],
    'glob' => [ qw(
        glob
        bsd_glob
        csh_glob
        GLOB_ERROR
        GLOB_CSH
        GLOB_NOMAGIC
        GLOB_QUOTE
        GLOB_TILDE
        GLOB_BRACE
        GLOB_NOCHECK
        GLOB_NOSORT
        GLOB_NOSPACE
        GLOB_ABEND
        GLOB_ALPHASORT
        GLOB_ALTDIRFUNC
    ) ],
);

# Constants for glob flags
use constant {
    GLOB_ERROR     => 0,
    GLOB_CSH       => 1,
    GLOB_NOMAGIC   => 2,
    GLOB_QUOTE     => 4,
    GLOB_TILDE     => 8,
    GLOB_BRACE     => 16,
    GLOB_NOCHECK   => 32,
    GLOB_NOSORT    => 64,
    GLOB_NOSPACE   => 128,
    GLOB_ABEND     => 256,
    GLOB_ALPHASORT => 512,
    GLOB_ALTDIRFUNC => 1024,
};

sub bsd_glob {
    my $pattern = shift;
    my $flags = shift || 0;

    return unless defined $pattern;

    if ($pattern eq '~' || $pattern =~ m{^~/}) {
        my @matches = _glob_one_pattern($pattern);
        return wantarray ? @matches : $matches[0];
    }

    if (! _has_glob_magic($pattern)) {
        my $literal = _dequote($pattern);
        return wantarray ? ($literal) : $literal;
    }

    my @matches = _glob_one_pattern($pattern);
    @matches = sort @matches unless $flags & GLOB_NOSORT;

    if (!@matches && ($flags & GLOB_NOCHECK)) {
        @matches = (_dequote($pattern));
    }

    return wantarray ? @matches : $matches[0];
}

# bsd_glob accepts one pattern. CORE::glob normally treats unquoted
# whitespace as a separator between patterns, which breaks paths containing
# spaces when this wrapper forwards its argument unchanged.
sub _glob_one_pattern {
    my ($pattern) = @_;
    return CORE::glob($pattern) unless $pattern =~ /\s/;

    $pattern =~ s/"/\\"/g;
    return CORE::glob('"' . $pattern . '"');
}

sub csh_glob {
    return bsd_glob(@_);
}

# Regular glob - just use built-in
sub glob {
    my $pattern = shift;
    return CORE::glob($pattern);
}

sub _has_glob_magic {
    my ($pattern) = @_;
    my $escaped = 0;
    for my $ch (split //, $pattern) {
        if ($escaped) {
            $escaped = 0;
            next;
        }
        if ($ch eq '\\') {
            $escaped = 1;
            next;
        }
        return 1 if $ch eq '*' || $ch eq '?' || $ch eq '[' || $ch eq '{';
    }
    return 0;
}

sub _dequote {
    my ($pattern) = @_;
    $pattern =~ s/\\(.)/$1/gs;
    return $pattern;
}

1;

__END__

=head1 NAME

File::Glob - Perl extension for BSD glob routine

=head1 SYNOPSIS

  use File::Glob ':glob';
  
  @list = bsd_glob('*.txt');

=head1 DESCRIPTION

This is a minimal implementation of File::Glob for PerlOnJava.
It provides basic glob functionality using Perl's built-in glob operator.

=head1 FUNCTIONS

=over 4

=item bsd_glob($pattern [, $flags])

Implements BSD-style globbing. Currently uses Perl's built-in glob.

=item glob($pattern)

Simple wrapper around Perl's built-in glob.

=back

=head1 CONSTANTS

Various GLOB_* constants are exported for compatibility.

=head1 AUTHOR

PerlOnJava Project

=cut
