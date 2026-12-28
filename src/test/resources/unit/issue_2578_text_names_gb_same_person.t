use strict;
use warnings;
use Test::More;

my $loaded = eval { require Text::Names::GB; 1 };
plan skip_all => 'Text::Names::GB and its prerequisites are not installed' unless $loaded;

Text::Names::GB->import('samePerson');
ok(samePerson('Fredrik Björklund', 'F Bjorklund'),
    'samePerson handles a normalized Unicode name through Text::LevenshteinXS');

done_testing();
