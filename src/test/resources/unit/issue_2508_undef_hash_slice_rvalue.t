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

done_testing;
