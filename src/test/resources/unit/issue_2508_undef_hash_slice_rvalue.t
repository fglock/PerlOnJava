use strict;
use warnings;
use Test::More;

package App::Prove::Plugin::TestArgs;
sub load {
    shift;
    my ($app_prove, $plugin_args) = @{ +shift }{ qw(app_prove args) };
}

package main;
my $ok = eval { App::Prove::Plugin::TestArgs->load; 1 };
ok !$ok, 'hash slice from an undefined reference dies';
like $@, qr/^Can't use an undefined value as a HASH reference/,
    'undefined hash slice reports the reference type';

$ok = eval { App::Prove::Plugin::TestArgs->load('file'); 1 };
ok !$ok, 'hash slice from a string dies';
like $@, qr/^Can't use string/, 'string hash slice reports the strict refs error';

my $hash;
my @slice = @{$hash}{qw(key)};
is scalar(@slice), 1, 'hash slice from an lvalue undefined reference autovivifies';
ok !defined($slice[0]), 'missing hash slice value is undef';
ok ref($hash) eq 'HASH', 'lvalue hash slice autovivifies its source';

done_testing;
