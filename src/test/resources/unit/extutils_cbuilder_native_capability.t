use strict;
use warnings;
use Config ();
use Test::More;

require ExtUtils::CBuilder;

{
    package Local::CBuilderCapabilityProbe;
    our @ISA = ('ExtUtils::CBuilder::Base');
    our ($compile_calls, $link_calls) = (0, 0);

    sub compile {
        $compile_calls++;
        return 'probe.o';
    }

    sub link {
        $link_calls++;
        die "controlled link failure\n";
    }
}

my $is_perlonjava = $Config::Config{archname} =~ /^java-/;
my $builder = bless {}, 'Local::CBuilderCapabilityProbe';
is($builder->have_compiler, 0, 'native compiler capability is unavailable');
is($builder->have_cplusplus, 0, 'native C++ compiler capability is unavailable');

if ($is_perlonjava) {
    is($Local::CBuilderCapabilityProbe::compile_calls, 0,
        'PerlOnJava does not compile a native capability probe');
    is($Local::CBuilderCapabilityProbe::link_calls, 0,
        'PerlOnJava does not link a native capability probe');
} else {
    is($Local::CBuilderCapabilityProbe::compile_calls, 2,
        'standard Perl retains its compile probes');
    is($Local::CBuilderCapabilityProbe::link_calls, 2,
        'standard Perl retains its link probes');
}

SKIP: {
    skip 'Java-backed XS loading requires PerlOnJava', 1 unless $is_perlonjava;
    require XSLoader;
    XSLoader::load('Math::Cephes', '0.5308');
    ok(abs(Math::Cephesc::ndtr(0) - 0.5) < 1e-12,
        'Java-backed XS replacement still loads');
}

done_testing();
