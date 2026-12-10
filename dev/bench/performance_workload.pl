use strict;
use warnings;
use Time::HiRes qw(time);

my $workload = shift @ARGV // die "usage: performance_workload.pl WORKLOAD\n";
my $root = $ENV{PERLONJAVA_REPO_ROOT} // '.';
my $BATCH_SIZE = {
    method_anchor => 1,
    closure_anchor => 1,
    method_anchor_lexical => 1,
    method_anchor_unused => 1,
    closure_anchor_implicit => 1,
    closure => 512,
    call_lexical_implicit => 512,
    call_lexical_explicit => 512,
    call_literal => 512,
    closure_constant => 512,
    method_get_implicit => 512,
    method_get_self => 512,
    method_add_lexical => 512,
    method_add_literal => 512,
    method_add_unused_arg => 512,
    method_return_self => 512,
    object_construct_release => 512,
    small_array_construct_push => 512,
    dispatch => 256,
    numeric => 64,
    string => 128,
    regex => 128,
    life => 1,
    json => 32,
}->{$workload} // die "unknown workload: $workload\n";
my %GENERAL_CHECKSUM = (
    call_lexical_implicit => '2',
    call_lexical_explicit => '2',
    call_literal => '18',
    closure_constant => '18',
    method_get_implicit => '23',
    method_get_self => '23',
    method_add_lexical => '24',
    method_add_literal => '24',
    method_add_unused_arg => '24',
    method_return_self => 'PerlOnJava::Bench::General',
    object_construct_release => '23',
    small_array_construct_push => '4',
);

my ($anchor_reset, $anchor_batch, $anchor_checksum);
if ($workload =~ /^method_anchor(?:_lexical|_unused)?$/) {
    local $ENV{PERLONJAVA_BENCH_LOAD_ONLY} = 1;
    my $loaded = do "$root/dev/bench/benchmark_method.pl";
    die "could not load benchmark_method.pl: $@ $!\n" unless $loaded;
    $anchor_reset = \&main::benchmark_method_reset;
    $anchor_batch = $workload eq 'method_anchor_lexical'
        ? \&main::benchmark_method_lexical_batch
        : $workload eq 'method_anchor_unused'
            ? \&main::benchmark_method_unused_batch
            : \&main::benchmark_method_batch;
    $anchor_reset->();
    $anchor_checksum = $anchor_batch->();
    $anchor_reset->();
}
elsif ($workload eq 'closure_anchor' || $workload eq 'closure_anchor_implicit') {
    local $ENV{PERLONJAVA_BENCH_LOAD_ONLY} = 1;
    my $loaded = do "$root/dev/bench/benchmark_closure.pl";
    die "could not load benchmark_closure.pl: $@ $!\n" unless $loaded;
    $anchor_batch = $workload eq 'closure_anchor_implicit'
        ? \&main::benchmark_closure_implicit_batch : \&main::benchmark_closure_batch;
    $anchor_checksum = $anchor_batch->();
}

my $closure_value = 17;
my $closure = sub { $closure_value * 3 + 2 };
my $constant = 17;
my $constant_closure = sub { $constant + 1 };

sub bench_return_arg_implicit { $_[0] + 1 }
sub bench_return_arg_explicit { return $_[0] + 1 }
sub bench_return_literal { 18 }

{
    package PerlOnJava::Bench::Dispatch;
    sub read_hash { return $_[0]->{value} + $_[1] }
}
my $dispatch_object = bless { value => 23 }, 'PerlOnJava::Bench::Dispatch';
my $dispatch_method = $dispatch_object->can('read_hash');

{
    package PerlOnJava::Bench::General;
    sub new { my ($class, %args) = @_; return bless { %args }, $class }
    sub get_implicit { $_[0]->{value} }
    sub get_self { my ($self) = @_; return $self->{value} }
    sub add_lexical { my ($self, $value) = @_; return $self->{value} + $value }
    sub return_self { my ($self) = @_; return $self }
}
my $general_object = bless { value => 23 }, 'PerlOnJava::Bench::General';
my $general_arg = 1;

our $NUMERIC_GLOBAL = 0;
my $text_seed = 'PerlOnJava-performance-window';
my $regex = qr/([A-Z][a-z]+)-([a-z]+)/;
my $regex_input = 'PerlOnJava-performance-window';
my ($json_encoder, $json_text);
if ($workload eq 'json') {
    require JSON::PP;
    $json_encoder = JSON::PP->new->canonical(1);
    my $json_source = {
        name => 'life-bitpacked', dimensions => [128, 100],
        flags => { deterministic => JSON::PP::true(), packed => 64 },
        values => [1, 2, 3, 5, 8, 13],
    };
    $json_text = $json_encoder->encode($json_source);
}

if ($workload eq 'life') {
    local $ENV{PERLONJAVA_LIFE_BENCH_LOAD} = 1;
    my $loaded = do "$root/examples/life_bitpacked.pl";
    die "could not load examples/life_bitpacked.pl: $@ $!\n" unless $loaded;
}

my $perform_one;
sub choose_workload {
if ($workload =~ /^method_anchor(?:_lexical|_unused)?$/) {
    $perform_one = $anchor_batch;
}
elsif ($workload eq 'closure_anchor' || $workload eq 'closure_anchor_implicit') {
    $perform_one = $anchor_batch;
}
elsif ($workload eq 'closure') {
    $perform_one = sub { $closure->() };
}
elsif ($workload eq 'call_lexical_implicit') {
    $perform_one = sub { bench_return_arg_implicit($general_arg) };
}
elsif ($workload eq 'call_lexical_explicit') {
    $perform_one = sub { bench_return_arg_explicit($general_arg) };
}
elsif ($workload eq 'call_literal') {
    $perform_one = sub { bench_return_literal() };
}
elsif ($workload eq 'closure_constant') {
    $perform_one = sub { $constant_closure->() };
}
elsif ($workload eq 'method_get_implicit') {
    $perform_one = sub { $general_object->get_implicit() };
}
elsif ($workload eq 'method_get_self') {
    $perform_one = sub { $general_object->get_self() };
}
elsif ($workload eq 'method_add_lexical') {
    $perform_one = sub { $general_object->add_lexical($general_arg) };
}
elsif ($workload eq 'method_add_literal') {
    $perform_one = sub { $general_object->add_lexical(1) };
}
elsif ($workload eq 'method_add_unused_arg') {
    $perform_one = sub { $general_object->add_lexical($general_arg, 0) };
}
elsif ($workload eq 'method_return_self') {
    $perform_one = sub { ref($general_object->return_self()) };
}
elsif ($workload eq 'object_construct_release') {
    $perform_one = sub {
        my $object = PerlOnJava::Bench::General->new(value => 23);
        return $object->{value};
    };
}
elsif ($workload eq 'small_array_construct_push') {
    $perform_one = sub {
        my @values = (1, 2, 3);
        push @values, $general_arg;
        return scalar @values;
    };
}
elsif ($workload eq 'dispatch') {
    $perform_one = sub { $dispatch_method->($dispatch_object, 5) };
}
elsif ($workload eq 'numeric') {
    $perform_one = sub {
        my $local = 0;
        $NUMERIC_GLOBAL = 1;
        for my $i (1 .. 64) {
            $local = (($local * 3) + $i) & 0x7FFFFFFF;
            $NUMERIC_GLOBAL = ($NUMERIC_GLOBAL + ($local & 31)) & 0x7FFFFFFF;
        }
        return $local + $NUMERIC_GLOBAL;
    };
}
elsif ($workload eq 'string') {
    $perform_one = sub {
        my $value = $text_seed;
        $value = substr($value, 2, 18) . ':' . uc(substr($value, 0, 4));
        $value = reverse($value) . substr($text_seed, -5);
        return length($value) . ':' . substr($value, 3, 7);
    };
}
elsif ($workload eq 'regex') {
    $perform_one = sub {
        return $regex_input =~ $regex ? "$1:$2" : 'no-match';
    };
}
elsif ($workload eq 'life') {
    $perform_one = sub {
        return main::benchmark_life_flat64(128, 100, 50);
    };
}
elsif ($workload eq 'json') {
    $perform_one = sub {
        my $decoded = $json_encoder->decode($json_text);
        return $decoded->{values}[5] + $decoded->{dimensions}[0];
    };
}
else {
    die "unhandled workload: $workload\n";
}
}
choose_workload();

sub backend_report {
    my @units = (run_worker => \&run_worker, perform_one => $perform_one);
    if ($workload =~ /^method_anchor(?:_lexical|_unused)?$/) {
        my $loop = $workload eq 'method_anchor_lexical' ? \&main::loop_method_call_lexical
            : $workload eq 'method_anchor_unused' ? \&main::loop_method_call_unused
            : \&main::loop_method_call;
        push @units, loop => $loop, callee => \&Foo::add;
    } elsif ($workload eq 'closure_anchor' || $workload eq 'closure_anchor_implicit') {
        push @units, callee => ($workload eq 'closure_anchor'
            ? main::benchmark_closure_target() : main::benchmark_closure_implicit_target());
        push @units, loop => \&main::loop_call_closure if $workload eq 'closure_anchor';
    } elsif ($workload eq 'closure') {
        push @units, callee => $closure;
    } elsif ($workload eq 'dispatch') {
        push @units, callee => $dispatch_method;
    } elsif ($workload eq 'life') {
        push @units, callee => \&main::benchmark_life_flat64,
            kernel => \&main::next_generation_flat64_into,
            count => \&main::count_live_cells_flat;
    } elsif ($workload eq 'json') {
        push @units, callee => $json_encoder->can('decode');
    }
    my @backends;
    while (@units) {
        my ($name, $code) = splice(@units, 0, 2);
        my $backend = !defined($code) ? 'unknown'
            : defined(&Internals::jperl_cv_backend)
                ? Internals::jperl_cv_backend($code) : 'unavailable';
        push @backends, qq("$name":"$backend");
    }
    my $main_backend = defined(&Internals::jperl_main_backend)
        ? Internals::jperl_main_backend() : 'unavailable';
    push @backends, qq("main_program":"$main_backend");
    return join(',', @backends);
}

sub run_worker {
$| = 1;
print qq({"ready":true,"workload":"$workload"}\n);

while (my $line = <STDIN>) {
    # The runner sends a single numeric field. Avoid loading the JSON module
    # into unrelated workloads, but retain the general JSON input protocol
    # for callers that send additional fields or a different representation.
    my $request;
    if ($line =~ /\A\s*\{\s*"seconds"\s*:\s*([0-9]+(?:\.[0-9]+)?(?:[eE][+-]?[0-9]+)?)\s*\}\s*\z/) {
        $request = { seconds => 0 + $1 };
    } else {
        require JSON::PP;
        $request = eval { JSON::PP::decode_json($line) };
    }
    if (!$request || ref($request) ne 'HASH'
            || !defined($request->{seconds}) || $request->{seconds} <= 0) {
        print qq({"error":"expected a positive seconds field"}\n);
        next;
    }
    my $seconds = 0 + $request->{seconds};

    $anchor_reset->() if $workload =~ /^method_anchor(?:_lexical|_unused)?$/;
    my @cpu_before = times();
    my $start = time();
    my $operations = 0;
    my $checksum;
    while (time() - $start < $seconds) {
        for (1 .. $BATCH_SIZE) {
            $checksum = $perform_one->();
        }
        $operations += $BATCH_SIZE;
    }
    my $wall_seconds = time() - $start;
    my @cpu_after = times();
    my $cpu_seconds = ($cpu_after[0] + $cpu_after[1])
            - ($cpu_before[0] + $cpu_before[1]);
    my $checksum_verified = 0;
    my $reported_checksum = $checksum;
    if ($workload =~ /^method_anchor(?:_lexical|_unused)?$/) {
        my $expected = 400_080_000 + ($operations - 1) * 800_000_000;
        die "method anchor checksum mismatch: got $checksum expected $expected\n"
                unless "$checksum" eq "$expected";
        $reported_checksum = $anchor_checksum;
        $checksum_verified = 1;
    }
    elsif ($workload eq 'closure_anchor' || $workload eq 'closure_anchor_implicit') {
        die "closure anchor checksum mismatch: got $checksum expected $anchor_checksum\n"
                unless "$checksum" eq "$anchor_checksum";
        $reported_checksum = $anchor_checksum;
        $checksum_verified = 1;
    }
    elsif (exists $GENERAL_CHECKSUM{$workload}) {
        my $expected = $GENERAL_CHECKSUM{$workload};
        die "$workload checksum mismatch: got $checksum expected $expected\n"
                unless "$checksum" eq $expected;
        $reported_checksum = $expected;
        $checksum_verified = 1;
    }
    my $units_per_operation = $workload eq 'life' ? 50
            : ($workload =~ /^method_anchor(?:_lexical|_unused)?$/
                || $workload eq 'closure_anchor' || $workload eq 'closure_anchor_implicit')
                ? 20_000 : 1;
    my $safe_checksum = "$reported_checksum";
    my $safe_result = "$checksum";
    for ($safe_checksum, $safe_result) {
        s/([\\"])/\\$1/g;
        s/([\x00-\x1f])/sprintf('\\u%04x', ord($1))/ge;
    }
    my $verified = $checksum_verified ? 'true' : 'false';
    my $unit_backends = backend_report();
    my $probe_available = defined(&Internals::jperl_cv_backend)
        && defined(&Internals::jperl_main_backend) ? 'true' : 'false';
    print qq({"workload":"$workload","target_seconds":$seconds,"wall_seconds":$wall_seconds,)
        . qq("cpu_seconds":$cpu_seconds,"operations":$operations,"operation_units":$units_per_operation,)
        . qq("work_units":) . ($operations * $units_per_operation)
        . qq(,"checksum":"$safe_checksum","result_checksum":"$safe_result","checksum_verified":$verified,)
        . qq("backend_probe_available":$probe_available,"unit_backends":{$unit_backends}}\n);

}
}
run_worker();
