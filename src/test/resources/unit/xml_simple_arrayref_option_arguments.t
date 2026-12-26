use strict;
use warnings;
use Test::More;

# XML::Simple 2.25 uses this implicit-@_ path to forward XMLin options through
# parse_string before handle_options checks the name/value pairs. Keep the
# reducer self-contained so the regression does not depend on XML::Parser or
# an installed XML::Simple distribution.
{
    package XML::Simple;

    sub new { bless {}, shift }

    sub _get_object {
        my $self;
        if ($_[0] && UNIVERSAL::isa($_[0], 'XML::Simple')) {
            $self = shift;
        }
        else {
            $self = XML::Simple->new();
        }
        return $self;
    }

    sub XMLin {
        my $self = &_get_object;
        my $target = shift;
        return $self->parse_string(\$target, @_);
    }

    sub parse_string {
        my $self = &_get_object;
        my $string = shift;
        return $self->handle_options('in', @_);
    }

    sub handle_options {
        my $self = shift;
        my $direction = shift;
        die 'Options must be name=>value pairs (odd number supplied)' if @_ % 2;
        my %options = @_;
        return \%options;
    }
}

my $options = XML::Simple::XMLin(
    '<rpc-lite><class>x</class><params>foo</params></rpc-lite>',
    ForceArray => ['params'],
);
is_deeply($options->{ForceArray}, ['params'],
    'array-reference option survives implicit @_ forwarding');

done_testing();
