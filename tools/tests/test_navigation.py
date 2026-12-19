import sys
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path
sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from check_navigation import center, require_home


def screen(title='Afused', focused=True, bounds='[100,600][500,800]', description='Afused'):
    return ET.fromstring(f'<hierarchy><node resource-id="com.gathin.tvhome:id/card" content-desc="{description}" focused="{str(focused).lower()}" bounds="{bounds}"/><node resource-id="com.gathin.tvhome:id/heroName" text="{title}"/></hierarchy>')


class NavigationEvidenceTest(unittest.TestCase):
    def test_stale_title_fails_even_when_focus_returned(self):
        with self.assertRaises(AssertionError):
            require_home(screen(title='SmartTube'), 'Afused', (300, 700))

    def test_lost_focus_is_not_reported_as_success(self):
        with self.assertRaises(AssertionError):
            require_home(screen(focused=False), 'Afused')

    def test_landed_on_wrong_tile_fails(self):
        with self.assertRaises(AssertionError):
            require_home(screen(bounds='[700,600][1100,800]'), 'Afused', (300, 700))

    def test_identity_rejects_a_rebound_tile_at_the_same_coordinates(self):
        with self.assertRaises(AssertionError):
            require_home(screen(description='SmartTube'), 'Afused', (300, 700), 'Afused')

    def test_recreated_header_may_shift_a_row_but_not_jump_to_another_row(self):
        require_home(screen(bounds='[100,607][500,807]'), 'Afused', (300, 700), 'Afused')
        with self.assertRaises(AssertionError):
            require_home(screen(bounds='[100,900][500,1100]'), 'Afused', (300, 700), 'Afused')

    def test_small_raster_rounding_is_tolerated_but_invisible_tiles_are_not(self):
        self.assertEqual((301, 700), require_home(screen(bounds='[101,600][501,800]'), 'Afused', (300, 700)))
        with self.assertRaises(ValueError):
            center('[0,0][0,0]')


if __name__ == '__main__':
    unittest.main()
