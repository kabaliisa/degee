-- A photo of the artist themself, shown big on the home screen and on their page. Separate from a
-- release's cover: a cover belongs to one record, the photo belongs to the person. Null until they
-- upload one, and the app falls back to the generated artwork.
ALTER TABLE artists ADD COLUMN photo_key VARCHAR(200);
