use strict;
use warnings;
use B ();
use Test::More;

my $named = B::svref_2object(\&Local::MissingCV::unimplemented);
isa_ok($named->ROOT, 'B::NULL');
isa_ok($named->START, 'B::NULL');
is($named->GV->STASH->NAME, 'Local::MissingCV', 'the named glob retains its own package');
is($named->GV->SAFENAME, 'unimplemented', 'the named glob exposes its printable subroutine name');
is($named->STASH->NAME, 'main', 'the forward CV retains the reference-site package');

sub implemented { return 'value' }
my $live = B::svref_2object(\&implemented);
ok(!$live->ROOT->isa('B::NULL'), 'implemented Perl code has an optree');
is($live->GV->SAFENAME, 'implemented', 'defined glob name remains available');

is(B::safename("\cAfoo"), '^Afoo', 'control-character glob name has a caret representation');

done_testing;
