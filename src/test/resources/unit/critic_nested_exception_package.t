use strict;
use warnings;
use Test::More;

plan skip_all => 'set PERL_CRITIC_TEST_ROOT and dependency paths in PERL5LIB'
    unless $ENV{PERL_CRITIC_TEST_ROOT};

unshift @INC, "$ENV{PERL_CRITIC_TEST_ROOT}/lib";
my @warnings;
{
    local $SIG{__WARN__} = sub { push @warnings, @_ };
    require Perl::Critic::Exception::Configuration::Option::Global::ParameterValue;
}

is(Perl::Critic::Exception::Configuration::Option::Global::ParameterValue->description,
   'A problem with the value of a global parameter.', 'child gets its generated description');
is(Perl::Critic::Exception::Configuration::Option::Global->description,
   'A problem with global Perl::Critic configuration.', 'parent gets its generated description');
is_deeply(\@warnings, [], 'nested generated classes do not redefine unrelated package subs');
done_testing;
