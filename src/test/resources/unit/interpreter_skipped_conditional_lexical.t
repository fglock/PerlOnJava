use strict;
use warnings;
use Test::More;

our $TODO;
my @data = (
  just_id =>   ['=id'], [id => id => 'id="id"'],
  just_name => [':name'], [name => name => 'name="name"'],
  id_name   => ['=i :n'], [id => i => name => n => 'id="i" name="n"'],
  name_id   => [':n =i'], [name => n => id => i => 'name="n" id="i"'],
  name_id2  => [':n', '=i'], [name => n => id => i => 'name="n" id="i"'],
  spaces    => ['a="1 2"'], [a => '1 2' => 'a="1 2"'],
  spaces2   => ['a="1 2" b="3 4"'], [a => '1 2' => b => '3 4' => 'a="1 2" b="3 4"'],
  spaces2   => [qq(a="1 2"\n b="3 4")], [a => '1 2' => b => '3 4' => qq(a="1 2" b="3 4")],
  name_id   => [qq(\n:n\n   =i)], [name => n => id => i => qq(name="n" id="i")],
  bareword  => ['a=foo/bar.baz::stuff32'], [a => 'foo/bar.baz::stuff32' => 'a="foo/bar.baz::stuff32"'],
  TODO => 'quote escaping',
    quote_string => ['this="thing \\"with quotes\\""'],
      ['this="thing %20with quotes%20"'],
);

{
    my $n = -1;
    sub get () { $data[++$n] }
}

my @observed;
while (my $name = get) {
    ((my $todo), $name) = (get, get) if ($name eq 'TODO');
    my ($in, $exp) = (get, get);
    local $TODO = $todo if ($todo);
    my $string = pop(@$exp);
    ok(ref($in) eq 'ARRAY' && ref($exp) eq 'ARRAY',
        "$name record has list data");
    ok(defined($string) && length($string),
        "$name expected output is available");
    push @observed, [$name, defined($todo) ? $todo : ''];
}

is_deeply(\@observed, [
    ['just_id', ''], ['just_name', ''], ['id_name', ''], ['name_id', ''],
    ['name_id2', ''], ['spaces', ''], ['spaces2', ''], ['spaces2', ''],
    ['name_id', ''], ['bareword', ''], ['quote_string', 'quote escaping'],
], 'skipped conditional lexical stays undef and TODO row materializes its value');

done_testing;
