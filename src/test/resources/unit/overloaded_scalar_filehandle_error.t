use strict;
use warnings;
use Test::More tests => 2;

{
    package Local::StringOverloadOnly;
    use overload '""' => sub { 'handle-name' }, fallback => 1;
}

my $value = bless {}, 'Local::StringOverloadOnly';
my $result = eval '<$value>';
my $error = $@;
ok !defined($result), 'angle read on a non-handle fails';
like $error, qr/Not a GLOB reference/,
    'angle read reports the reference type instead of an unopened handle';
