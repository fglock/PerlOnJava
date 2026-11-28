use 5.018;
use strict;
use warnings;
use feature 'lexical_subs';
no warnings 'experimental::lexical_subs';
use Attribute::Handlers;
use Carp qw(carp);
use Test::More tests => 2;

our @warnings;
BEGIN { $SIG{__WARN__} = sub { push @warnings, @_ } }

BEGIN {
    package Local::CarpAttribute;
    use Carp qw(carp);
    our @CARP_NOT = qw(Attribute::Handlers);
    @Attribute::Handlers::CARP_NOT = qw(attributes);

    sub UNIVERSAL::SourceLocation :ATTR(CODE,BEGIN) {
        my ($package, $glob) = @_;
        no strict 'refs';
        carp 'Ignoring source-location attribute on anonymous subroutine'
            if *{$glob}{NAME} eq 'ANON';
        return;
    }
}

my sub marked :SourceLocation { }

like($warnings[0], qr/compile_time_attribute_carp_location\.t line \d+/,
    'compile-time Carp warning points to the Perl attribute declaration');
unlike($warnings[0], qr/\.java line \d+/, 'compile-time Carp warning omits Java source location');
