use strict;
use warnings;
use Test::More;
use File::Temp qw(tempdir);
use File::Spec;

my $dir = tempdir(CLEANUP => 1);

{
    open my $fh, '>', File::Spec->catfile($dir, 'Issue2590Constructs.pm') or die $!;
    print {$fh} <<'EOF';
package Issue2590::Struct;
sub create {
    my ($class, $val) = @_;
    return "$class:$val";
}
1;
EOF
    close $fh;
}

{
    open my $fh, '>', File::Spec->catfile($dir, 'Issue2590Parent.pm') or die $!;
    print {$fh} <<'EOF';
package Issue2590;
use Issue2590Constructs;
sub Struct {
    return Issue2590::Struct->create(@_);
}
1;
EOF
    close $fh;
}

unshift @INC, $dir;
require Issue2590Parent;

is(Issue2590::Struct('ok'), 'Issue2590::Struct:ok',
    'qualified class dispatch Issue2590::Struct->create works when sub Struct collides in another file');

done_testing();
