use strict;
use warnings;
use Test::More;
use Class::MOP;

{
    my $anon = sub { 1 };
    my ($pkg, $name) = Class::MOP::get_code_info($anon);
    is($pkg, 'main', 'plain anon coderef package is main');
    is($name, '__ANON__', 'plain anon coderef name is __ANON__');
}

{
    my $blessed_anon = bless sub { 1 }, 'My::Blessed::Code';
    my ($pkg, $name) = Class::MOP::get_code_info($blessed_anon);
    is($pkg, 'main', 'blessed anon coderef package is main');
    is($name, '__ANON__', 'blessed anon coderef name is __ANON__');
}

{
    {
        package My::Test::NamedPkg;
        sub named_sub { 42 }
    }
    my $blessed_named = bless \&My::Test::NamedPkg::named_sub, 'My::Blessed::Named';
    my ($pkg, $name) = Class::MOP::get_code_info($blessed_named);
    is($pkg, 'My::Test::NamedPkg', 'blessed named coderef package');
    is($name, 'named_sub', 'blessed named coderef name');
}

{
    for my $non_code (undef, 'string', {}, bless({}, 'My::Blessed::Hash')) {
        my @res = Class::MOP::get_code_info($non_code);
        is(scalar @res, 0, 'non-coderef returns empty list');
    }
}

{
    {
        package My::Test::HasBlessedMethod;
        sub real_method { 1 }
        *imported_blessed = bless sub { 2 }, 'My::Blessed::TypeConstraint';
    }
    my @warnings;
    local $SIG{__WARN__} = sub { push @warnings, @_ };
    my $meta = Class::MOP::Class->initialize('My::Test::HasBlessedMethod');
    my @methods = sort $meta->get_method_list;
    is_deeply(\@warnings, [], 'get_method_list emits no warnings for blessed coderef in stash');
    ok((grep { $_ eq 'real_method' } @methods), 'real_method is in method list');
}

done_testing();
