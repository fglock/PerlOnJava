use strict;
use warnings;

BEGIN {
    my $root = $ENV{DBIC_CLASS_TEST_ROOT};
    unless (defined($root) && -d "$root/t/lib" && -d "$root/lib") {
        print "1..0 # SKIP set DBIC_CLASS_TEST_ROOT to a DBIx::Class checkout\n";
        exit 0;
    }

    $ENV{DBICTEST_NO_MAKEFILE_VERIFICATION} ||= 1;
    unshift @INC, "$root/t/lib", "$root/lib", "$root/blib/lib";
}

use DBICTest;

my $schema = q{
  package DBICTest::Schema::MiniSingle;
  use base 'DBIx::Class::Core';
  __PACKAGE__->table('mini_single');
  __PACKAGE__->add_columns('foo_id' => { data_type => 'integer' });
  __PACKAGE__->set_primary_key('foo_id');
  __PACKAGE__->has_many('links' => 'DBICTest::Schema::MiniLinkMissing' => 'foo_id');
  1;
};

my $loaded = eval $schema;
my $error = $@;
print "1..2\n";
if ($loaded) {
    print "ok 1 - dynamic schema eval registers its has_many accessor\n";
} else {
    print "not ok 1 - dynamic schema eval registers its has_many accessor\n";
    $error =~ s/^/# /mg;
    print $error;
}
if ($loaded && DBICTest::Schema::MiniSingle->can('links')) {
    print "ok 2 - dynamic schema exposes the generated relationship method\n";
} else {
    print "not ok 2 - dynamic schema exposes the generated relationship method\n";
}

exit($loaded ? 0 : 1);
