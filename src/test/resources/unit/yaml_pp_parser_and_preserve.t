use strict;
use warnings;
use File::Temp qw(tempfile);
use Scalar::Util qw(refaddr);
use Test::More;
use YAML::PP;

{
    package Fixture::YamlParser;
    sub new { bless {}, shift }
    sub receiver { $_[0]->{receiver} }
    sub set_receiver { $_[0]->{receiver} = $_[1] }
    sub set_reader { $_[0]->{reader} = $_[1] }

    sub parse {
        my ($self) = @_;
        my $receiver = $self->receiver;
        my $input = $self->{reader}->read;
        $receiver->stream_start_event({});
        $receiver->document_start_event({ implicit => 1 });
        $receiver->scalar_event({ style => 1, value => "custom:$input" });
        $receiver->document_end_event({ implicit => 1 });
        $receiver->stream_end_event({});
    }
}

my $source = "key: value\n";
my ($file_handle, $filename) = tempfile(UNLINK => 1);
print {$file_handle} $source or die "write $filename: $!";
close $file_handle or die "close $filename: $!";

my $custom = YAML::PP->new(parser => Fixture::YamlParser->new);
isa_ok($custom, 'YAML::PP');
is($custom->load_string($source), "custom:$source",
    'load_string consumes the supplied parser events');
is($custom->load_file($filename), "custom:$source",
    'load_file consumes the supplied parser events');

my $anchored = "---\nfirst: &named value\nsecond: *named\n";
my $preserving = YAML::PP->new(preserve => 1);
my $mapping = $preserving->load_string($anchored);
my ($first_address, $second_address) = map { refaddr($_) } @{$mapping}{qw(first second)};
ok(defined $first_address && defined $second_address && $first_address == $second_address,
    'preserve mode retains one object for the anchor and its alias');
is($preserving->dump_string($mapping), $anchored,
    'preserve mode emits the original anchor and alias names');
is_deeply(YAML::PP->new->load_string($source), { key => 'value' },
    'the default parser loads ordinary mappings');

done_testing();
