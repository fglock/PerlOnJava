use strict;
use warnings;
use Config;
use Test::More tests => 8;

my $is_perlonjava = $Config{archname} =~ /^java-/;
if ($is_perlonjava) {
    require PerlOnJava::ProviderManifest;
} else {
    my $path = './src/main/perl/lib/PerlOnJava/ProviderManifest.pm';
    require $path;
    $INC{'PerlOnJava/ProviderManifest.pm'} = $path;
}

my $provider = PerlOnJava::ProviderManifest->provider_for('Term::ReadKey');
ok($provider, 'Term::ReadKey has a bundled provider entry');
is($provider ? $provider->{version} : undef, '2.38',
    'provider supports the Term::ReadKey 2.38 API');
is($provider ? $provider->{provider} : undef, 'java-xs',
    'provider is Java-backed');
is($provider ? $provider->{shadow_policy} : undef, 'forbidden',
    'unsupported XS distribution cannot shadow provider');

SKIP: {
    skip 'CPAN prerequisite integration is PerlOnJava-specific', 4
        unless $is_perlonjava;

    require CPAN::Module;
    require CPAN::Distribution;
    require CPAN::Meta::Requirements;

    {
        package Local::TermReadKeyProvider;
        our @ISA = qw(CPAN::Module);
        sub id { $_[0]{ID} }
    }

    my $module = bless { ID => 'Term::ReadKey' }, 'Local::TermReadKeyProvider';
    my $requirements = CPAN::Meta::Requirements->new;
    $requirements->add_minimum('Term::ReadKey', '2.20');
    my ($status, $selected) = CPAN::Distribution::_perlonjava_provider_requirement(
        $module, $requirements, 'Term::ReadKey');
    is($status, 1, 'Grips::Cmd Term::ReadKey prerequisite is satisfied');
    is($selected ? $selected->{module} : undef, 'Term::ReadKey',
        'resolver selects the bundled provider');

    ok(eval { require Term::ReadKey; 1 }, 'bundled Term::ReadKey module loads');
    ok(defined &Term::ReadKey::termoptions, 'bundled provider exposes Term::ReadKey functions');
}
