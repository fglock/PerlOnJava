use strict;
use warnings;
use Test::More tests => 8;
use File::Path qw(make_path);
use File::Spec;
use File::Temp qw(tempdir);

require './dev/import-perl5/sync.pl';

my $directory = tempdir(CLEANUP => 1);
my $generated_dir = File::Spec->catdir($directory, 'generated');
my $target_dir = File::Spec->catdir($directory, 'checkout', 'unicore');
make_path($generated_dir) or die "Cannot create $generated_dir: $!";

my @names = qw(Name.pl UCD.pl Decomposition.pl);
for my $name (@names) {
    my $path = File::Spec->catfile($generated_dir, $name);
    open my $fh, '>', $path or die "Cannot create $path: $!";
    print {$fh} "# generated $name\n";
    close $fh or die "Cannot close $path: $!";
    chmod 0644, $path or die "Cannot chmod $path: $!";
}

ok(publish_generated_unicode_core_tables($generated_dir, $target_dir),
   'publishes all generated Unicode core tables');
for my $name (@names) {
    my $path = File::Spec->catfile($target_dir, $name);
    open my $fh, '<', $path or die "Cannot read $path: $!";
    is(do { local $/; <$fh> }, "# generated $name\n",
       "$name contents are copied");
}
is_deeply([map {
    (stat File::Spec->catfile($target_dir, $_))[2] & 07777
} @names], [0644, 0644, 0644], 'generated file modes are preserved');

my $incomplete_dir = File::Spec->catdir($directory, 'incomplete');
make_path($incomplete_dir) or die "Cannot create $incomplete_dir: $!";
for my $name (qw(Name.pl UCD.pl)) {
    my $path = File::Spec->catfile($incomplete_dir, $name);
    open my $fh, '>', $path or die "Cannot create $path: $!";
    print {$fh} "# generated $name\n";
    close $fh or die "Cannot close $path: $!";
}
my $incomplete_target = File::Spec->catdir($directory, 'incomplete-checkout');
my $warning = '';
my $published = do {
    local $SIG{__WARN__} = sub { $warning .= join '', @_ };
    publish_generated_unicode_core_tables($incomplete_dir, $incomplete_target);
};
ok(!$published && $warning =~ /did not produce Decomposition\.pl/,
   'rejects an incomplete generated table set');
ok(!-e File::Spec->catfile($incomplete_target, 'Name.pl'),
   'does not publish a partial table set');
is(scalar(glob(File::Spec->catfile($incomplete_target, '.Unicode-sync-*'))),
   undef, 'removes staged files after a missing table');
