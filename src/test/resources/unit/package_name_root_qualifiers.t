use strict;
use warnings;
use Test::More;

# Perl ignores a leading "::" and a leading "main::" that qualifies a
# further name: "main::Foo", "::Foo" and "::main::Foo" all name package Foo,
# for class-name strings, bless, and qualified symbol names. "main::",
# "main::::Foo" and "::" are not shortened.

package Base;
sub kind { "base" }

package Other;
our @ISA = ('Base');
our $scalar = 5;
our %hash = (a => 1);
sub own { "own" }

package main;

my @spellings = ('Other', 'main::Other', '::Other', 'main::main::Other', '::main::Other');

for my $class (@spellings) {
    ok($class->isa('Base'), "'$class'->isa('Base')");
    ok(UNIVERSAL::isa($class, 'Base'), "UNIVERSAL::isa('$class', 'Base')");
    ok($class->can('kind'), "'$class'->can('kind')");
    ok($class->DOES('Base'), "'$class'->DOES('Base')");
    is($class->own, 'own', "'$class'->own");
}

for my $target ('Base', 'main::Base', '::Base', 'main::main::Base') {
    ok(Other->isa($target), "Other->isa('$target')");
}
ok(Other->isa('main::Other'), 'isa with a main-qualified class');

is(ref(bless {}, 'main::Other'), 'Other', 'bless into main::Other gives Other');
is(ref(bless {}, '::Other'), 'Other', 'bless into ::Other gives Other');
is(ref(bless {}, 'main::main::Other'), 'Other', 'bless into main::main::Other');
is(ref(bless {}, '::main::Other'), 'Other', 'bless into ::main::Other');
is(ref(bless {}, 'main'), 'main', 'bless into main');
is(ref(bless {}, 'main::'), 'main::', 'bless into main:: is not shortened');
is(ref(bless {}, 'main::::Other'), 'main::::Other', 'bless into main::::Other is not shortened');

{
    my $obj = bless {}, 'main::Other';
    is($obj->own, 'own', 'object blessed through main:: dispatches to Other');
    ok($obj->isa('Base'), 'object blessed through main:: inherits');
}

{
    no strict 'refs';
    is(scalar(@{"main::Other::ISA"}), 1, 'symbolic @main::Other::ISA');
    is(scalar(@{"::Other::ISA"}), 1, 'symbolic @::Other::ISA');
    is(${"main::Other::scalar"}, 5, 'symbolic $main::Other::scalar');
    is(scalar(keys %{"main::Other::hash"}), 1, 'symbolic %main::Other::hash');
    is(&{"main::Other::own"}(), 'own', 'symbolic &main::Other::own');
    ok(defined &{"main::main::Other::own"}, 'defined &main::main::Other::own');
}

{
    $main::Pkg2::value = 1;
    @main::Pkg2::list = (1, 2);
    is($Pkg2::value, 1, '$main::Pkg2::value is $Pkg2::value');
    is(scalar(@Pkg2::list), 2, '@main::Pkg2::list is @Pkg2::list');
    sub main::Pkg2::f { 'f' }
    is(Pkg2::f(), 'f', 'sub main::Pkg2::f defines Pkg2::f');
    our $plain = 'main';
    is($main::plain, 'main', '$main::plain stays in main');
    is($::plain, 'main', '$::plain is $main::plain');
}

{
    my $err = eval { 'Unseen::'->kind; 1 } ? '' : $@;
    like($err, qr/via package "Unseen::" \(perhaps you forgot to load "Unseen::"\?\)/,
        'a missing package named with a trailing :: reports the load hint');
}

{
    # A bareword class name drops its trailing "::", unlike a string.
    for my $type ('Other', 'Other::') {
        my $ok = eval "sub { my $type \$obj = shift; 1 }";
        ok(!$@, "typed lexical declaration with bareword $type");
    }
    for my $type ('Missing9', 'Missing9::') {
        eval "sub { my $type \$obj = shift; 1 }";
        like($@, qr/No such class Missing9/, "typed lexical with missing class $type");
    }
}

{
    # Unqualified names in a package declared as main::Foo live in Foo::,
    # including subs imported into it through the caller's package name.
    package RootImportSource;
    sub import {
        my $caller = caller;
        no strict 'refs';
        *{"${caller}::imported_fn"} = sub { "imported:@_" };
    }
}

{
    my $ok = eval q{
        package main::RootDeclared;
        BEGIN { RootImportSource->import }
        sub local_fn { "local" }
        our $pkg_var = "pv";
        sub call_imported { imported_fn "x" }
        1;
    };
    ok($ok, 'imported sub parses as a list operator in main::Foo') or diag $@;
    is(RootDeclared::call_imported(), "imported:x", 'imported sub reached through main::Foo');
    ok(defined &RootDeclared::imported_fn, 'imported sub stored under Foo::');
    ok(defined &RootDeclared::local_fn, 'declared sub stored under Foo::');
    is($RootDeclared::pkg_var, "pv", 'package variable stored under Foo::');
}

done_testing();
