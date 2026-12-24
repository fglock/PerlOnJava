use strict;
use warnings;
use Carp qw(confess);
use Test::More tests => 6;

{
    package LocalTraceFactory;
    sub wrapper {
        my ($prefix) = @_;
        return eval $prefix . q{
            sub {
                local *__ANON__ = 'LocalTraceTarget::wrapper';
                shift->target(@_);
            }
        };
    }

    package LocalTraceTarget;
    sub target { die "delegated failure\n"; }
}

my $object = bless {}, 'LocalTraceTarget';
for my $prefix ('', "#line 42 delegate-source.t\n") {
    no strict 'refs';
    no warnings 'redefine';
    *{'LocalTraceTarget::wrapper'} = LocalTraceFactory::wrapper($prefix);
    local $SIG{__DIE__} = \&confess;
    eval { $object->wrapper };
    my $trace = $@;
    like($trace, qr/delegated failure/, 'the delegated exception is caught');
    like($trace, qr/LocalTraceTarget::target/, 'the target method is in the trace');
    like($trace, qr/LocalTraceTarget::wrapper/, 'the generated frame carries its localized name');
}
