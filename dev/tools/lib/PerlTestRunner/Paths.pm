package PerlTestRunner::Paths;

use strict;
use warnings;
use Cwd qw(abs_path);
use File::Spec;

use Exporter 'import';
our @EXPORT_OK = qw(module_distribution_root);

sub module_distribution_root {
    my ($test_file, $repository_root) = @_;
    return unless defined $test_file && defined $repository_root;

    my $absolute_repository = abs_path($repository_root)
        or return;
    my $absolute_test = abs_path(File::Spec->rel2abs($test_file, $absolute_repository))
        or return;
    my $perl5_root = abs_path(File::Spec->catdir($absolute_repository, 'perl5_t'))
        or return;
    my ($volume, $path) = File::Spec->splitpath($absolute_test);
    my $directory = File::Spec->catpath($volume, $path, '');

    while (length($directory) && $directory ne $perl5_root) {
        my $within_perl5 = File::Spec->abs2rel($directory, $perl5_root);
        if ($within_perl5 ne File::Spec->updir
                && $within_perl5 !~ /^\.\.(?:[\\\/]|$)/
                && -d File::Spec->catdir($directory, 't', 'lib')) {
            return File::Spec->abs2rel($directory, $absolute_repository);
        }
        my $parent = abs_path(File::Spec->catdir($directory, File::Spec->updir));
        last unless defined $parent;
        last if $parent eq $directory;
        $directory = $parent;
    }

    return;
}

1;
