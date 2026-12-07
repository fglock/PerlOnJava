use strict;
use warnings;
use Test::More tests => 3;
use File::Temp qw(tempdir);

my $directory = tempdir(CLEANUP => 1);

{
package Locale::Wolowitz;
use strict;
use warnings;
use Carp qw(carp croak);

sub load_path {
    my ($self, $path) = @_;

    croak "You must provide a path to localization directory." unless $path;
    $self->{locales} ||= {};

    if (-d $path) {
        opendir(PATH, $path) || croak "Can't open localization directory: $!";
        my @files = grep { /^[^.].*\.json$/ } readdir PATH;
        closedir PATH || carp "Can't close localization directory: $!";
        return \@files;
    }

    return [];
}
}

my (@warnings, $files, $error);
{
    local $SIG{__WARN__} = sub { push @warnings, @_ };
    $files = eval { Locale::Wolowitz::load_path({}, $directory) };
    $error = $@;
}
ok(!$error, 'localized directory loader accepts its bareword handle') or diag $error;
is_deeply($files, [], 'directory loader reads JSON entries from the handle');
is_deeply(\@warnings, [], 'closedir succeeds before the trailing carp expression');
