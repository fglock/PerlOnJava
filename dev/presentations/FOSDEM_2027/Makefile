.PHONY: help java perl serve count

PORT ?= 8000

help:
	@echo "FOSDEM 2027 decks:"
	@echo "  make java   - Free Java devroom deck   (slides-java.md)"
	@echo "  make perl   - Perl and Raku devroom deck (slides-perl.md)"
	@echo "  make count  - Slide count per deck (limit: 20)"
	@echo ""
	@echo "Keys: arrows navigate, S speaker notes, F fullscreen, O overview."
	@echo "PDF:  open the deck URL with &print-pdf appended and print to PDF."

java:
	@$(MAKE) serve DECK=java

perl:
	@$(MAKE) serve DECK=perl

serve:
	@echo "http://localhost:$(PORT)/index.html?deck=$(DECK)  (Ctrl+C to stop)"
	@(sleep 1 && (open "http://localhost:$(PORT)/index.html?deck=$(DECK)" 2>/dev/null || \
		xdg-open "http://localhost:$(PORT)/index.html?deck=$(DECK)" 2>/dev/null || true)) &
	@python3 -m http.server $(PORT)

count:
	@for f in slides-java.md slides-perl.md; do \
		printf '%s: %s slides\n' $$f $$(( $$(grep -c '^---$$' $$f) + 1 )); \
	done
