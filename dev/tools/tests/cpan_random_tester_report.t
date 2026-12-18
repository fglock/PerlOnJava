use strict;
use warnings;

use File::Spec;
use FindBin;
use Test::More;

my $root = File::Spec->rel2abs(
    File::Spec->catdir($FindBin::Bin, '..', '..', '..'));
my $tool = File::Spec->catfile($root, 'dev', 'tools', 'cpan_random_tester.pl');

open my $fh, '<', $tool or die "cannot read $tool: $!";
my $source = do { local $/; <$fh> };
close $fh or die "cannot close $tool: $!";

my ($classifier_source) = $source =~ /(sub categorize_error \{.*?)(?=\n\nsub pass_percentage)/s;
ok(defined $classifier_source, 'extracted the report failure classifier');
eval $classifier_source;
die "cannot load report failure classifier: $@" if $@;

is(categorize_error({ error => 'TIMEOUT (runtime >600s)' }), 'Time out',
    'timeout failures have a dedicated report group');
is(categorize_error({ error => 'XS unsupported' }), 'XS unsupported',
    'unsupported XS failures have a dedicated report group');
is(categorize_error({ error => '3/4 subtests failed' }), 'Some tests fail',
    'test failures have a descriptive report group');
is(categorize_error({ error => 'Build failed' }), 'Fail',
    'other failures use the general report group');

my ($stream_classifier_source) = $source =~ /(sub new_streamed_test_block \{.*?)(?=\nsub finish_streamed_test_block)/s;
ok(defined $stream_classifier_source, 'extracted streamed test-block parsing');
sub is_bundled_skip_output { 0 }
sub is_perlonjava_distropref_skip_output { 0 }
eval $stream_classifier_source;
die "cannot load streamed test-block parser: $@" if $@;

my $block = new_streamed_test_block('Example-XS-1.0');
update_streamed_test_block($block,
    'Example::XS: XS module not supported on PerlOnJava');
ok($block->{xs_unsupported},
    'streamed PerlOnJava XS diagnostics are marked for report classification');

done_testing();
