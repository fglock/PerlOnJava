use strict;
use warnings;
use File::Temp qw(tempfile);
use IO::Handle;
use Test::More tests => 3;

my ($writer, $path) = tempfile();
binmode $writer, ':raw';
my $expected = pack 'C*', 0x3c, 0xE2, 0x99, 0xA5, 0x3e, 0x0a;
print {$writer} $expected or die "write fixture: $!";
close $writer or die "close fixture: $!";

{
    package PSGIResponseTransferFixture;

    sub new { bless { body => undef }, shift }

    sub body {
        $_[0]->{body} = $_[1] if @_ > 1;
        return $_[0]->{body};
    }

    sub from_psgi_response {
        my ($self, $psgi_res) = @_;
        my ($status, $headers, $body) = @$psgi_res;
        $self->{status} = $status;
        if (defined $body) {
            ref $body eq 'ARRAY'
                ? $self->body(join('', @$body))
                : $self->body($body);
        }
        return $self;
    }
}

sub build_response_from_file {
    my ($path) = @_;
    open my $fh, '<:raw', $path or die "open fixture: $!";
    my $response = PSGIResponseTransferFixture->new
        ->from_psgi_response([200, [], $fh]);
    return $response;
}

my $response = build_response_from_file($path);
is($response->{status}, 200, 'PSGI status transfers with the body');
is(ref($response->body), 'GLOB', 'PSGI response retains the raw filehandle');
my $got = $response->body->getline;
is($got, $expected, 'transferred filehandle remains readable with raw bytes');
