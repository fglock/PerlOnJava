use strict;
use warnings;
use Test::More tests => 6;
use Attribute::Handlers;

our @locations;

sub SourceLocation :ATTR(CODE,RAWDATA) {
    my (undef, undef, undef, undef, undef, undef, $file, $line) = @_;
    push @locations, [$file, $line];
}

my $named_line = 14;
#line 14 "attribute_handlers_callback_source_location.t"
sub named_with_attribute :SourceLocation { }

is($locations[0][0], __FILE__, 'named code attribute reports its source file');
is($locations[0][1], $named_line, 'named code attribute reports its declaration line');

eval qq{#line 42 "attribute_handler_eval.t"\nsub eval_with_attribute :SourceLocation { }};
is($@, '', 'eval code attribute compiles');
is($locations[1][0], 'attribute_handler_eval.t', 'eval code attribute reports #line filename');
is($locations[1][1], 42, 'eval code attribute reports #line number');
is(scalar @locations, 2, 'one callback ran for each attributed declaration');
