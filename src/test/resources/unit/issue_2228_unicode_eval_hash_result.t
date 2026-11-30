use strict;
use warnings;
use utf8;
use Encode qw(encode decode);
use feature ();
use Test::More;

BEGIN {
    package Mojo::Base;
    sub import {
        strict->import;
        warnings->import;
        utf8->import;
        feature->import(':5.16');
    }
    $INC{'Mojo/Base.pm'} = __FILE__;
}

my $octets = encode('UTF-8', <<'CONFIG');
{ routes => [{
    under => {
      '/управление' => sub {
        my $c = shift;
        return 1 if $c->current_route('login') || $c->user;
        $c->redirect_to('login');
        return;
      },
    },
    routes => [
      { any => '/blah/:id', to => {controller => 'Blah', action => 'index'} },
      { get => '/вход', to => 'Login#index' },
      { post => '/вход', to => 'Login#index' },
      { any => '/lbah/:id', to => {controller => 'Lbah', action => 'index'} },
    ],
}] };
CONFIG
my $content = decode('UTF-8', $octets);
my $code = 'package Mojolicious::Plugin::Config::Sandbox; no warnings;'
    . 'sub app; local *app = sub {}; use Mojo::Base -strict; '
    . $content;
my $config = eval $code;
is($@, '', 'decoded Unicode configuration evaluates without error');
is(ref($config), 'HASH', 'decoded configuration eval returns the outer hash reference');
is(scalar(@{$config->{routes}[0]{routes}}), 4, 'nested route descriptions remain in the hash result');

done_testing;
