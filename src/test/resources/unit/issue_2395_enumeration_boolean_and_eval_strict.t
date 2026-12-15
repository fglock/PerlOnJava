use strict;
use warnings;
use Test::More;
use FindBin;
use lib "$FindBin::Bin/fixtures/Enumeration03";
use Enumeration;
use SubClass;

my $e1 = new SubClass(SubClass::test);
my $e2 = new SubClass(SubClass::test);
my $x  = new SubClass(SubClass::a);
my $y  = new Enumeration(qw(this is a test));
$y->set('test');

ok $e1->is_any($e2, $x, $y), 'is_any with various object arguments';
ok $e2->is('test'), 'boolean is_any leaves its object arguments intact';
ok !$e1->is_none($e2, $x, $y), 'is_none with various object arguments';

our $value;
my $result = eval q{ $main::value = this eq 'this'; 1 };
ok(!defined($result), 'inherited strict subs rejects an unimported bareword in eval');
like($@, qr/Bareword "this" not allowed while "strict subs" in use/,
    'inherited strict-subs error is reported by eval');

{
    no strict 'subs';
    $result = eval q{ $main::value = this eq 'this'; 1 };
    is($@, '', 'eval without inherited strict subs accepts the bareword');
    is($result, 1, 'eval without inherited strict subs executes');

    $result = eval q{ use strict 'subs'; $main::value = this eq 'this'; 1 };
    ok(!defined($result), 'explicit strict subs rejects an unimported bareword in eval');
    like($@, qr/Bareword "this" not allowed while "strict subs" in use/,
        'explicit strict-subs error is reported by eval');
}

done_testing();
