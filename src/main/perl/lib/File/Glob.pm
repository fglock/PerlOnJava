package File::Glob;

use strict;
use warnings;

our $VERSION = '1.39';

use Exporter 'import';

our @EXPORT_OK = qw(
    bsd_glob
    csh_glob
    GLOB_ERR
    GLOB_ERROR
    GLOB_CSH
    GLOB_LIMIT
    GLOB_MARK
    GLOB_NOCASE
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
        GLOB_ERR
        GLOB_ERROR
        GLOB_CSH
        GLOB_LIMIT
        GLOB_MARK
        GLOB_NOCASE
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
        bsd_glob
        GLOB_ERR
        GLOB_ERROR
        GLOB_CSH
        GLOB_LIMIT
        GLOB_MARK
        GLOB_NOCASE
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

# The glob flag values follow Perl's bundled BSD glob implementation. The bundled
# implementation interprets GLOB_NOCHECK and GLOB_NOSORT; consumers also
# import the remaining flags when constructing portable flag masks.
use constant {
    GLOB_ERR       => 4,
    GLOB_ERROR     => 0,
    GLOB_CSH       => 11904,
    GLOB_LIMIT     => 16384,
    GLOB_MARK      => 8,
    GLOB_NOCASE    => 4096,
    GLOB_NOMAGIC   => 512,
    GLOB_QUOTE     => 1024,
    GLOB_TILDE     => 2048,
    GLOB_BRACE     => 128,
    GLOB_NOCHECK   => 16,
    GLOB_NOSORT    => 32,
    GLOB_NOSPACE   => -1,
    GLOB_ABEND     => -2,
    GLOB_ALPHASORT => 8192,
    GLOB_ALTDIRFUNC => 64,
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
    my $windows_path = _is_windows_path_pattern($pattern);
    my $escaped = 0;
    for my $ch (split //, $pattern) {
        if ($escaped) {
            $escaped = 0;
            next;
        }
        if ($ch eq '\\') {
            next if $windows_path;
            $escaped = 1;
            next;
        }
        return 1 if $ch eq '*' || $ch eq '?' || $ch eq '[' || $ch eq '{';
    }
    return 0;
}

sub _is_windows_path_pattern {
    my ($pattern) = @_;
    return 0 unless $^O eq 'MSWin32';

    return 1 if $pattern =~ m{\A(?:[A-Za-z]:[\\/]|\\\\)};
    return 1 if $pattern =~ /\s/ && $pattern =~ m{[\\/]};
    return 0;
}

sub _dequote {
    my ($pattern) = @_;
    return $pattern if _is_windows_path_pattern($pattern);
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
