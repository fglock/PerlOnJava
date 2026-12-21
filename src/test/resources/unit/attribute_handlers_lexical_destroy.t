use strict;
use warnings;
use Test::More tests => 2;
use Attribute::Handlers;

our $destroyed = 0;

sub UNIVERSAL::TrackLifetime :ATTR(SCALAR) { }

{
    package AttributeHandlers::Tracked;
    sub DESTROY { ++$main::destroyed }
}

{
    my $value :TrackLifetime;
    $value = bless {}, 'AttributeHandlers::Tracked';
    is($destroyed, 0, 'attributed lexical owns the assigned object in scope');
}

is($destroyed, 1, 'attributed lexical releases its object at scope exit');
