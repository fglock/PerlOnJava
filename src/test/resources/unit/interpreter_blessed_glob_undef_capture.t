use strict;
use warnings;

use File::Spec;
use Scalar::Util qw(refaddr);
use Test::More tests => 2;

{
    package Local::CapturedUnlinkingHandle;
    use Scalar::Util qw(refaddr);

    our %PATH_FOR;

    sub new {
        my ($class, $path) = @_;
        open my $handle, '>', $path or die "open $path: $!";
        bless $handle, $class;
        $PATH_FOR{refaddr($handle)} = $path;
        return $handle;
    }

    sub DESTROY {
        my ($self) = @_;
        my $path = delete $PATH_FOR{refaddr($self)};
        close $self;
        unlink $path if defined $path;
    }
}

my $path = File::Spec->catfile(
    File::Spec->tmpdir,
    join('-', 'perlonjava-interpreter-glob-undef', $$, time, int(rand(1_000_000))),
);

END { unlink $path if defined $path && -e $path }

my $handle = Local::CapturedUnlinkingHandle->new($path);
ok(-f $path, 'returned blessed glob remains live in the caller');
undef $handle;
ok(!-e $path, 'undef releases the blessed glob despite an END block capture');
