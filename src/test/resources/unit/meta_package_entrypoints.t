use strict;
use warnings;
use Test::More;
use meta;

my $package = meta::get_package('MetaPackageEntryPoints::Explicit');
isa_ok($package, 'meta::package', 'get_package returns a package object');
is($package->name, 'MetaPackageEntryPoints::Explicit',
    'get_package preserves the requested package name');

{
    package MetaPackageEntryPoints::Caller;
    sub package_meta { meta::get_this_package() }
}

my $caller_package = MetaPackageEntryPoints::Caller::package_meta();
isa_ok($caller_package, 'meta::package',
    'get_this_package returns a package object');
is($caller_package->name, 'MetaPackageEntryPoints::Caller',
    'get_this_package identifies the direct caller package');

$package->add_named_sub(answer => sub { 42 });
is(MetaPackageEntryPoints::Explicit::answer(), 42,
    'package object can install a named subroutine');

done_testing();
